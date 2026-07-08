# Active/Active Site Toggling for a Spring + Quartz Application — Concept + Runnable Demo

A single guide that merges two documents:

- **Part A — The design** (portable to *any* Spring + Quartz app with a JDBC job store): why only one
  site should run the scheduler, and the one rule that drives the whole architecture.
- **Part B — A from-scratch runnable demo** (Spring + Quartz + PostgreSQL, plain `main()`): a complete,
  copy-pasteable app you can run as two instances and watch fail over.

Run the demo to see it work; use Part A to adapt it to a real codebase.

**Reference versions:** Java 8 · Spring 4.3.3.RELEASE · Quartz 2.2.3. Demo DB: PostgreSQL 10+.
Production reference (NJM): Hibernate 5, Oracle, clustered `JobStoreTX`.

---

# PART A — The Design

## 1. Problem

- Two (or more) sites run the same application with the same architecture (active/active, e.g.
  MAIN ⇄ HOT DR).
- Scheduled jobs must fire on **exactly one** site, or work is duplicated.
- Which site "owns" Quartz must be switchable **at runtime**, without redeploying, by an operator
  flipping a database flag. Failover should happen automatically within a short poll interval.

## 2. Solution in one sentence

Each site periodically reads a small control table; the site whose configured name is currently
active calls `scheduler.start()`, every other site keeps its scheduler in `scheduler.standby()`.

## 3. The one rule that drives the whole design

> **The "am I the active site?" check must NOT be a Quartz job.**

`scheduler.standby()` halts **all** triggers. If the check were itself a Quartz trigger, then once a
site goes to stand-by the check would never fire again — it could never wake the scheduler back up.
**Deadlock.**

Therefore the checker runs on an **independent JDK thread** (`ScheduledExecutorService`), completely
outside the Quartz lifecycle. This is non-negotiable and is the core of the design.

```
   +---------------------------+          +-----------------------------+
   |  Watchdog thread          |  reads   |  DB: control table          |
   |  (ScheduledExecutorSvc)   |--------->|  (name, is_active)          |
   |  every N seconds          |          +-----------------------------+
   +------------+--------------+
                | start() / standby()
                v
   +---------------------------+
   |  Quartz Scheduler         |  (JDBC JobStore, optionally clustered)
   +---------------------------+
```

## 4. Prerequisites / assumptions

| Item | Requirement |
|------|-------------|
| Quartz job store | JDBC (`JobStoreTX` / `JobStoreCMT`). Works with `isClustered=true` too. |
| Scheduler bean | Spring `org.springframework.scheduling.quartz.SchedulerFactoryBean`. |
| DB visibility | All sites must read the **same or replicated** control table so a flag change on one side is seen by the others. |
| Site identity | Each site knows its own name from config (property / env var / `-D` system property). |

## 5. Runtime behavior

1. **Boot** — scheduler created **stand-by** on every site; jobs registered but idle.
2. Every `pollIntervalSeconds`, each site calls `isSiteActive(mySiteName)`.
3. The **active** site: `start()` → its jobs fire. Every **passive** site: stays stand-by.
4. **Failover** — operator flips the flags on the shared/replicated DB. Within ≤ one poll interval
   the old owner calls `standby()` and the new owner calls `start()`.
5. With a **clustered** JDBC store, the stand-by node does not acquire triggers, so the active node
   owns all firing; triggers missed during the brief switch window are handled by Quartz **misfire**
   policy on resume.

## 6. Edge cases & notes

- **DBs not in sync** (separate, non-replicated): an operator must update *every* site's table, or the
  toggle is inconsistent. Prefer a shared or replicated control table.
- **Split-brain guard**: enforce a single active row at the DB level (constraint / partial unique
  index / trigger). Even so, a clustered Quartz JDBC store will not double-fire a given trigger; the
  site flag is the coarse on/off switch.
- **`standby()` vs `shutdown()`**: use `standby()` — it is reversible (`start()` resumes). `shutdown()`
  is terminal and cannot be restarted on the same instance.
- **Exception handling is mandatory** inside the watchdog tick. A single uncaught exception permanently
  kills a `scheduleWithFixedDelay` task.
- **Misfires**: for `SimpleTrigger repeatForever` jobs use a smart / `FIRE_NOW` /
  `NEXT_WITH_REMAINING` misfire policy so a resumed scheduler doesn't storm-fire everything it missed
  while passive.
- **Clock/timezone**: sites should share a clock source; large skew affects misfire calculations and
  clustered check-ins.

---

# PART B — From-Scratch Runnable Demo (Spring + Quartz + PostgreSQL)

A complete, runnable **standalone** application that reproduces the architecture above in minimal
form. Run **two instances** against one PostgreSQL database; only the instance whose site is flagged
`is_active` runs the Quartz scheduler and fires the test job. Flip the flag and watch the job fail
over to the other instance within one poll interval.

Build: Maven. No web server — a plain `main()`.

## 7. How it works (the whole idea in 6 lines)

1. Quartz uses a **clustered JDBC job store** on PostgreSQL, so both instances share the same jobs.
2. The `SchedulerFactoryBean` is set `autoStartup=false` → each instance boots in **stand-by**.
3. A **watchdog thread** (NOT a Quartz job) polls a small `app_sites` table every few seconds.
4. If *this* instance's site (`-Dapp.site.name`) has `is_active=true` → it calls `scheduler.start()`.
5. Otherwise it calls `scheduler.standby()`. A stand-by scheduler never fires the job.
6. The watchdog can't be a Quartz job because `standby()` freezes all Quartz triggers — it would never
   fire again to restart. Hence a plain `ScheduledExecutorService`.

```
 instance MAIN (-Dapp.site.name=MAIN)          instance HOT_DR (-Dapp.site.name=HOT_DR)
 ┌───────────────────────────┐                 ┌───────────────────────────┐
 │ watchdog: MAIN active?  Y  │                 │ watchdog: HOT_DR active? N │
 │ scheduler.start()          │                 │ scheduler.standby()        │
 │ HelloJob fires every 10s   │                 │ (idle)                     │
 └────────────┬──────────────┘                 └────────────┬──────────────┘
              │           both read/write the same PostgreSQL │
              └───────────────►  qrtz_*  +  app_sites  ◄──────┘
```

## 8. Project layout

```
quartz-active-site-demo/
├─ pom.xml
├─ db/
│  ├─ 1_quartz_tables_postgres.sql     # Quartz 2.2.3 schema (QRTZ_ tables)
│  └─ 2_app_sites.sql                  # the control table + seed
└─ src/main/
   ├─ java/com/example/quartzdemo/
   │  ├─ Application.java               # main() – boots Spring, waits
   │  ├─ HelloJob.java                  # the one test job
   │  ├─ SitesDao.java                  # reads app_sites via JdbcTemplate
   │  └─ SiteAwareSchedulerWatchdog.java# the watchdog (start/standby)
   └─ resources/
      ├─ applicationContext.xml
      ├─ quartz.properties
      ├─ app.properties
      └─ log4j.properties
```

## 9. `pom.xml`

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.example</groupId>
    <artifactId>quartz-active-site-demo</artifactId>
    <version>1.0.0</version>
    <packaging>jar</packaging>

    <properties>
        <maven.compiler.source>1.8</maven.compiler.source>
        <maven.compiler.target>1.8</maven.compiler.target>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <spring.version>4.3.3.RELEASE</spring.version>
        <quartz.version>2.2.3</quartz.version>
    </properties>

    <dependencies>
        <!-- Spring: context (DI), jdbc (JdbcTemplate), context-support (SchedulerFactoryBean) -->
        <dependency>
            <groupId>org.springframework</groupId>
            <artifactId>spring-context</artifactId>
            <version>${spring.version}</version>
        </dependency>
        <dependency>
            <groupId>org.springframework</groupId>
            <artifactId>spring-jdbc</artifactId>
            <version>${spring.version}</version>
        </dependency>
        <dependency>
            <groupId>org.springframework</groupId>
            <artifactId>spring-context-support</artifactId>
            <version>${spring.version}</version>
        </dependency>

        <!-- Quartz 2.2.3 (pulls c3p0 for its JDBC connection pool transitively) -->
        <dependency>
            <groupId>org.quartz-scheduler</groupId>
            <artifactId>quartz</artifactId>
            <version>${quartz.version}</version>
        </dependency>

        <!-- PostgreSQL JDBC driver (Java 8 compatible) -->
        <dependency>
            <groupId>org.postgresql</groupId>
            <artifactId>postgresql</artifactId>
            <version>42.2.27</version>
        </dependency>

        <!-- Logging: slf4j + log4j 1.2 (Quartz logs via slf4j) -->
        <dependency>
            <groupId>org.slf4j</groupId>
            <artifactId>slf4j-log4j12</artifactId>
            <version>1.7.25</version>
        </dependency>
    </dependencies>

    <build>
        <finalName>quartz-active-site-demo</finalName>
        <plugins>
            <!-- Build a runnable fat jar so we can start two instances easily -->
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-shade-plugin</artifactId>
                <version>3.2.4</version>
                <executions>
                    <execution>
                        <phase>package</phase>
                        <goals><goal>shade</goal></goals>
                        <configuration>
                            <transformers>
                                <transformer implementation="org.apache.maven.plugins.shade.resource.ManifestResourceTransformer">
                                    <mainClass>com.example.quartzdemo.Application</mainClass>
                                </transformer>
                            </transformers>
                        </configuration>
                    </execution>
                </executions>
            </plugin>
        </plugins>
    </build>
</project>
```

## 10. Database setup

### 10a. Create the database
```bash
createdb quartzdemo          # or: psql -c "CREATE DATABASE quartzdemo;"
```

### 10b. `db/1_quartz_tables_postgres.sql` — Quartz 2.2.3 schema
This is the standard `tables_postgres.sql` shipped in the Quartz 2.2.3 distribution
(`docs/dbTables/tables_postgres.sql`), reproduced here so the demo is self-contained.

```sql
DROP TABLE IF EXISTS qrtz_fired_triggers;
DROP TABLE IF EXISTS qrtz_paused_trigger_grps;
DROP TABLE IF EXISTS qrtz_scheduler_state;
DROP TABLE IF EXISTS qrtz_locks;
DROP TABLE IF EXISTS qrtz_simple_triggers;
DROP TABLE IF EXISTS qrtz_cron_triggers;
DROP TABLE IF EXISTS qrtz_simprop_triggers;
DROP TABLE IF EXISTS qrtz_blob_triggers;
DROP TABLE IF EXISTS qrtz_triggers;
DROP TABLE IF EXISTS qrtz_job_details;
DROP TABLE IF EXISTS qrtz_calendars;

CREATE TABLE qrtz_job_details (
    SCHED_NAME VARCHAR(120) NOT NULL,
    JOB_NAME  VARCHAR(200) NOT NULL,
    JOB_GROUP VARCHAR(200) NOT NULL,
    DESCRIPTION VARCHAR(250) NULL,
    JOB_CLASS_NAME   VARCHAR(250) NOT NULL,
    IS_DURABLE BOOL NOT NULL,
    IS_NONCONCURRENT BOOL NOT NULL,
    IS_UPDATE_DATA BOOL NOT NULL,
    REQUESTS_RECOVERY BOOL NOT NULL,
    JOB_DATA BYTEA NULL,
    PRIMARY KEY (SCHED_NAME,JOB_NAME,JOB_GROUP)
);

CREATE TABLE qrtz_triggers (
    SCHED_NAME VARCHAR(120) NOT NULL,
    TRIGGER_NAME VARCHAR(200) NOT NULL,
    TRIGGER_GROUP VARCHAR(200) NOT NULL,
    JOB_NAME  VARCHAR(200) NOT NULL,
    JOB_GROUP VARCHAR(200) NOT NULL,
    DESCRIPTION VARCHAR(250) NULL,
    NEXT_FIRE_TIME BIGINT NULL,
    PREV_FIRE_TIME BIGINT NULL,
    PRIORITY INTEGER NULL,
    TRIGGER_STATE VARCHAR(16) NOT NULL,
    TRIGGER_TYPE VARCHAR(8) NOT NULL,
    START_TIME BIGINT NOT NULL,
    END_TIME BIGINT NULL,
    CALENDAR_NAME VARCHAR(200) NULL,
    MISFIRE_INSTR SMALLINT NULL,
    JOB_DATA BYTEA NULL,
    PRIMARY KEY (SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP),
    FOREIGN KEY (SCHED_NAME,JOB_NAME,JOB_GROUP)
        REFERENCES qrtz_job_details(SCHED_NAME,JOB_NAME,JOB_GROUP)
);

CREATE TABLE qrtz_simple_triggers (
    SCHED_NAME VARCHAR(120) NOT NULL,
    TRIGGER_NAME VARCHAR(200) NOT NULL,
    TRIGGER_GROUP VARCHAR(200) NOT NULL,
    REPEAT_COUNT BIGINT NOT NULL,
    REPEAT_INTERVAL BIGINT NOT NULL,
    TIMES_TRIGGERED BIGINT NOT NULL,
    PRIMARY KEY (SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP),
    FOREIGN KEY (SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP)
        REFERENCES qrtz_triggers(SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP)
);

CREATE TABLE qrtz_cron_triggers (
    SCHED_NAME VARCHAR(120) NOT NULL,
    TRIGGER_NAME VARCHAR(200) NOT NULL,
    TRIGGER_GROUP VARCHAR(200) NOT NULL,
    CRON_EXPRESSION VARCHAR(120) NOT NULL,
    TIME_ZONE_ID VARCHAR(80),
    PRIMARY KEY (SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP),
    FOREIGN KEY (SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP)
        REFERENCES qrtz_triggers(SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP)
);

CREATE TABLE qrtz_simprop_triggers (
    SCHED_NAME VARCHAR(120) NOT NULL,
    TRIGGER_NAME VARCHAR(200) NOT NULL,
    TRIGGER_GROUP VARCHAR(200) NOT NULL,
    STR_PROP_1 VARCHAR(512) NULL,
    STR_PROP_2 VARCHAR(512) NULL,
    STR_PROP_3 VARCHAR(512) NULL,
    INT_PROP_1 INT NULL,
    INT_PROP_2 INT NULL,
    LONG_PROP_1 BIGINT NULL,
    LONG_PROP_2 BIGINT NULL,
    DEC_PROP_1 NUMERIC(13,4) NULL,
    DEC_PROP_2 NUMERIC(13,4) NULL,
    BOOL_PROP_1 BOOL NULL,
    BOOL_PROP_2 BOOL NULL,
    PRIMARY KEY (SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP),
    FOREIGN KEY (SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP)
        REFERENCES qrtz_triggers(SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP)
);

CREATE TABLE qrtz_blob_triggers (
    SCHED_NAME VARCHAR(120) NOT NULL,
    TRIGGER_NAME VARCHAR(200) NOT NULL,
    TRIGGER_GROUP VARCHAR(200) NOT NULL,
    BLOB_DATA BYTEA NULL,
    PRIMARY KEY (SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP),
    FOREIGN KEY (SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP)
        REFERENCES qrtz_triggers(SCHED_NAME,TRIGGER_NAME,TRIGGER_GROUP)
);

CREATE TABLE qrtz_calendars (
    SCHED_NAME VARCHAR(120) NOT NULL,
    CALENDAR_NAME  VARCHAR(200) NOT NULL,
    CALENDAR BYTEA NOT NULL,
    PRIMARY KEY (SCHED_NAME,CALENDAR_NAME)
);

CREATE TABLE qrtz_paused_trigger_grps (
    SCHED_NAME VARCHAR(120) NOT NULL,
    TRIGGER_GROUP  VARCHAR(200) NOT NULL,
    PRIMARY KEY (SCHED_NAME,TRIGGER_GROUP)
);

CREATE TABLE qrtz_fired_triggers (
    SCHED_NAME VARCHAR(120) NOT NULL,
    ENTRY_ID VARCHAR(95) NOT NULL,
    TRIGGER_NAME VARCHAR(200) NOT NULL,
    TRIGGER_GROUP VARCHAR(200) NOT NULL,
    INSTANCE_NAME VARCHAR(200) NOT NULL,
    FIRED_TIME BIGINT NOT NULL,
    SCHED_TIME BIGINT NOT NULL,
    PRIORITY INTEGER NOT NULL,
    STATE VARCHAR(16) NOT NULL,
    JOB_NAME VARCHAR(200) NULL,
    JOB_GROUP VARCHAR(200) NULL,
    IS_NONCONCURRENT BOOL NULL,
    REQUESTS_RECOVERY BOOL NULL,
    PRIMARY KEY (SCHED_NAME,ENTRY_ID)
);

CREATE TABLE qrtz_scheduler_state (
    SCHED_NAME VARCHAR(120) NOT NULL,
    INSTANCE_NAME VARCHAR(200) NOT NULL,
    LAST_CHECKIN_TIME BIGINT NOT NULL,
    CHECKIN_INTERVAL BIGINT NOT NULL,
    PRIMARY KEY (SCHED_NAME,INSTANCE_NAME)
);

CREATE TABLE qrtz_locks (
    SCHED_NAME VARCHAR(120) NOT NULL,
    LOCK_NAME  VARCHAR(40) NOT NULL,
    PRIMARY KEY (SCHED_NAME,LOCK_NAME)
);

CREATE INDEX idx_qrtz_j_req_recovery ON qrtz_job_details(SCHED_NAME,REQUESTS_RECOVERY);
CREATE INDEX idx_qrtz_t_next_fire_time ON qrtz_triggers(SCHED_NAME,NEXT_FIRE_TIME);
CREATE INDEX idx_qrtz_t_state ON qrtz_triggers(SCHED_NAME,TRIGGER_STATE);
CREATE INDEX idx_qrtz_t_nft_st ON qrtz_triggers(SCHED_NAME,NEXT_FIRE_TIME,TRIGGER_STATE);
CREATE INDEX idx_qrtz_ft_trig_inst_name ON qrtz_fired_triggers(SCHED_NAME,INSTANCE_NAME);
CREATE INDEX idx_qrtz_ft_inst_job_req_rcvry ON qrtz_fired_triggers(SCHED_NAME,INSTANCE_NAME,REQUESTS_RECOVERY);
```
Run it:
```bash
psql -d quartzdemo -f db/1_quartz_tables_postgres.sql
```

### 10c. `db/2_app_sites.sql` — the control table
```sql
DROP TABLE IF EXISTS app_sites;
CREATE TABLE app_sites (
    id        SERIAL PRIMARY KEY,
    name      VARCHAR(50) NOT NULL UNIQUE,
    is_active BOOLEAN     NOT NULL DEFAULT false
);

-- Split-brain guard: at most one active site.
CREATE UNIQUE INDEX ux_app_sites_one_active ON app_sites (is_active) WHERE is_active = true;

INSERT INTO app_sites (name, is_active) VALUES ('MAIN', true);
INSERT INTO app_sites (name, is_active) VALUES ('HOT_DR', false);
```
Run it:
```bash
psql -d quartzdemo -f db/2_app_sites.sql
```

**Failover** is then a single statement pair on the shared/replicated DB (clear the old active first
because the partial unique index forbids two active rows):
```sql
UPDATE app_sites SET is_active = false WHERE name = 'MAIN';
UPDATE app_sites SET is_active = true  WHERE name = 'HOT_DR';
```

## 11. Configuration files

### 11a. `src/main/resources/quartz.properties`
Quartz runs its own clustered JDBC job store on PostgreSQL (its own c3p0 pool).
```properties
# All instances MUST share the same instanceName to form a cluster; instanceId AUTO makes each node unique.
org.quartz.scheduler.instanceName = DemoClusteredScheduler
org.quartz.scheduler.instanceId   = AUTO

org.quartz.threadPool.class       = org.quartz.simpl.SimpleThreadPool
org.quartz.threadPool.threadCount = 5

org.quartz.jobStore.class               = org.quartz.impl.jdbcjobstore.JobStoreTX
org.quartz.jobStore.driverDelegateClass = org.quartz.impl.jdbcjobstore.PostgreSQLDelegate
org.quartz.jobStore.tablePrefix         = QRTZ_
org.quartz.jobStore.isClustered         = true
org.quartz.jobStore.clusterCheckinInterval = 20000
org.quartz.jobStore.dataSource          = demoDS

# Quartz-managed connection pool (c3p0, pulled transitively by quartz 2.2.3)
org.quartz.dataSource.demoDS.driver = org.postgresql.Driver
org.quartz.dataSource.demoDS.URL    = jdbc:postgresql://localhost:5432/quartzdemo
org.quartz.dataSource.demoDS.user   = postgres
org.quartz.dataSource.demoDS.password = postgres
org.quartz.dataSource.demoDS.maxConnections = 5
org.quartz.dataSource.demoDS.validationQuery = select 1
```

### 11b. `src/main/resources/app.properties`
```properties
db.url=jdbc:postgresql://localhost:5432/quartzdemo
db.user=postgres
db.password=postgres
watchdog.pollIntervalSeconds=5
```
> The site name is **not** here — it is passed per instance with `-Dapp.site.name=...` so two instances
> on the same machine differ. The Spring placeholder falls back to system properties. In production,
> bake the name into each site's own config (property file, env var, or `-D`).

### 11c. `src/main/resources/log4j.properties`
```properties
log4j.rootLogger=INFO, console
log4j.appender.console=org.apache.log4j.ConsoleAppender
log4j.appender.console.layout=org.apache.log4j.PatternLayout
log4j.appender.console.layout.ConversionPattern=%d{HH:mm:ss} %-5p [%t] %c{1} - %m%n

# Quieten Quartz's own cluster chatter; raise to DEBUG if you want to see check-ins.
log4j.logger.org.quartz=WARN
log4j.logger.com.mchange=WARN
log4j.logger.com.example.quartzdemo=INFO
```

### 11d. `src/main/resources/applicationContext.xml`
```xml
<?xml version="1.0" encoding="UTF-8"?>
<beans xmlns="http://www.springframework.org/schema/beans"
       xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
       xmlns:context="http://www.springframework.org/schema/context"
       xsi:schemaLocation="
         http://www.springframework.org/schema/beans
         http://www.springframework.org/schema/beans/spring-beans-4.3.xsd
         http://www.springframework.org/schema/context
         http://www.springframework.org/schema/context/spring-context-4.3.xsd">

    <!-- Resolve ${...}; system-properties-mode=FALLBACK lets ${app.site.name} come from -D -->
    <context:property-placeholder location="classpath:app.properties"
                                  system-properties-mode="FALLBACK"/>

    <!-- Datasource used ONLY to read app_sites (separate from Quartz's own pool) -->
    <bean id="sitesDataSource" class="org.springframework.jdbc.datasource.DriverManagerDataSource">
        <property name="driverClassName" value="org.postgresql.Driver"/>
        <property name="url"      value="${db.url}"/>
        <property name="username" value="${db.user}"/>
        <property name="password" value="${db.password}"/>
    </bean>
    <bean id="jdbcTemplate" class="org.springframework.jdbc.core.JdbcTemplate">
        <property name="dataSource" ref="sitesDataSource"/>
    </bean>
    <bean id="sitesDao" class="com.example.quartzdemo.SitesDao">
        <property name="jdbcTemplate" ref="jdbcTemplate"/>
    </bean>

    <!-- The one test job, registered durably in the shared job store -->
    <bean id="helloJobDetail" class="org.springframework.scheduling.quartz.JobDetailFactoryBean">
        <property name="jobClass"   value="com.example.quartzdemo.HelloJob"/>
        <property name="durability" value="true"/>
        <property name="name"       value="helloJob"/>
        <property name="group"      value="demo"/>
    </bean>
    <bean id="helloTrigger" class="org.springframework.scheduling.quartz.SimpleTriggerFactoryBean">
        <property name="jobDetail"      ref="helloJobDetail"/>
        <property name="name"           value="helloTrigger"/>
        <property name="group"          value="demo"/>
        <property name="startDelay"     value="0"/>
        <property name="repeatInterval" value="10000"/> <!-- every 10s -->
    </bean>

    <!-- Scheduler: autoStartup=false so the watchdog is the ONLY thing that starts it -->
    <bean id="scheduler" class="org.springframework.scheduling.quartz.SchedulerFactoryBean">
        <property name="autoStartup"                     value="false"/>
        <property name="schedulerName"                   value="DemoClusteredScheduler"/>
        <property name="configLocation"                  value="classpath:quartz.properties"/>
        <property name="overwriteExistingJobs"           value="true"/>
        <property name="waitForJobsToCompleteOnShutdown" value="true"/>
        <property name="jobDetails"><list><ref bean="helloJobDetail"/></list></property>
        <property name="triggers"><list><ref bean="helloTrigger"/></list></property>
    </bean>

    <!-- The watchdog: toggles this instance's scheduler start()/standby() from app_sites -->
    <bean id="siteWatchdog" class="com.example.quartzdemo.SiteAwareSchedulerWatchdog"
          init-method="init" destroy-method="stop"
          depends-on="scheduler, sitesDao">
        <property name="scheduler"           ref="scheduler"/>
        <property name="sitesDao"            ref="sitesDao"/>
        <property name="siteName"            value="${app.site.name}"/>
        <property name="pollIntervalSeconds" value="${watchdog.pollIntervalSeconds}"/>
    </bean>

</beans>
```
> Note: `ref="scheduler"` injects the underlying `org.quartz.Scheduler` because `SchedulerFactoryBean`
> is a `FactoryBean<Scheduler>`. With `autoStartup=false` the scheduler is created in stand-by, all jobs
> still self-register, and no passive site ever fires jobs during the startup window before the first
> poll.

## 12. Java classes

### 12a. `HelloJob.java` — the one test job
Quartz instantiates the job itself (not Spring), so it takes nothing from the container; it just logs
which instance fired it. `context.getScheduler().getSchedulerInstanceId()` proves *which* node ran.
```java
package com.example.quartzdemo;

import org.quartz.Job;
import org.quartz.JobExecutionContext;
import org.quartz.JobExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HelloJob implements Job {

    private static final Logger log = LoggerFactory.getLogger(HelloJob.class);

    @Override
    public void execute(JobExecutionContext context) throws JobExecutionException {
        String site = System.getProperty("app.site.name", "UNKNOWN");
        String instanceId;
        try {
            instanceId = context.getScheduler().getSchedulerInstanceId();
        } catch (Exception e) {
            instanceId = "?";
        }
        log.info(">>> HelloJob FIRED  |  site={}  |  quartzInstanceId={}", site, instanceId);
    }
}
```

### 12b. `SitesDao.java` — read the flag
```java
package com.example.quartzdemo;

import org.springframework.jdbc.core.JdbcTemplate;

public class SitesDao {

    private JdbcTemplate jdbcTemplate;

    /** @return true if a row with the given name has is_active = true */
    public boolean isSiteActive(String siteName) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM app_sites WHERE name = ? AND is_active = true",
                Integer.class, siteName);
        return count != null && count > 0;
    }

    public void setJdbcTemplate(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }
}
```

### 12c. `SiteAwareSchedulerWatchdog.java` — the core
```java
package com.example.quartzdemo;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import org.quartz.Scheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Polls app_sites on its own thread (NOT a Quartz job, because standby() would
 * freeze a Quartz-based poller) and toggles this instance's scheduler:
 * start() when this site is active, standby() otherwise.
 */
public class SiteAwareSchedulerWatchdog {

    private static final Logger log = LoggerFactory.getLogger(SiteAwareSchedulerWatchdog.class);

    private Scheduler scheduler;
    private SitesDao  sitesDao;
    private String    siteName;
    private int       pollIntervalSeconds = 5;

    private ScheduledExecutorService executor;

    public void init() {
        executor = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "site-watchdog");
                t.setDaemon(true);
                return t;
            }
        });
        // initialDelay 0 => decide immediately at startup, then every pollIntervalSeconds
        executor.scheduleWithFixedDelay(new Runnable() {
            @Override public void run() { tick(); }
        }, 0, pollIntervalSeconds, TimeUnit.SECONDS);

        log.info("Watchdog started for site '{}', polling every {}s", siteName, pollIntervalSeconds);
    }

    void tick() {
        try {
            boolean shouldRun = sitesDao.isSiteActive(siteName);
            if (shouldRun && scheduler.isInStandbyMode()) {
                scheduler.start();
                log.warn("Site '{}' ACTIVE  -> scheduler STARTED", siteName);
            } else if (!shouldRun && !scheduler.isInStandbyMode()) {
                scheduler.standby();
                log.warn("Site '{}' PASSIVE -> scheduler STOOD DOWN", siteName);
            }
            // else: already in the right state -> no-op
        } catch (Exception e) {
            // Fail-safe: never flip on a transient DB error; keep current state.
            log.error("Watchdog tick failed for site '" + siteName + "'; state unchanged", e);
        }
    }

    public void stop() {
        if (executor != null) executor.shutdownNow();
        log.info("Watchdog stopped for site '{}'", siteName);
    }

    public void setScheduler(Scheduler scheduler)          { this.scheduler = scheduler; }
    public void setSitesDao(SitesDao sitesDao)             { this.sitesDao = sitesDao; }
    public void setSiteName(String siteName)               { this.siteName = siteName; }
    public void setPollIntervalSeconds(int s)              { this.pollIntervalSeconds = s; }
}
```

Key behaviors:
- **Idempotent**: only calls `start()`/`standby()` when the state actually needs to change.
- **Fail-safe**: any exception → log and leave the scheduler as-is (never blindly stand down or start
  on a transient DB blip).
- **Daemon thread** and a `destroy-method` so redeploys don't leak the thread.

### 12d. `Application.java` — main()
```java
package com.example.quartzdemo;

import org.springframework.context.support.ClassPathXmlApplicationContext;

public class Application {
    public static void main(String[] args) throws Exception {
        String site = System.getProperty("app.site.name");
        if (site == null || site.trim().isEmpty()) {
            System.err.println("Missing -Dapp.site.name=<MAIN|HOT_DR>");
            System.exit(1);
        }
        ClassPathXmlApplicationContext ctx =
                new ClassPathXmlApplicationContext("applicationContext.xml");
        ctx.registerShutdownHook();   // triggers watchdog.stop() + scheduler shutdown on Ctrl+C
        System.out.println("=== Instance up for site '" + site + "'. Ctrl+C to stop. ===");
        Thread.currentThread().join(); // keep the JVM alive
    }
}
```

## 13. Build

```bash
mvn clean package
# produces target/quartz-active-site-demo.jar (runnable fat jar)
```

## 14. Run two instances

Open **two terminals** (same machine is fine — `instanceId=AUTO` keeps them distinct):

**Terminal A — MAIN (active):**
```bash
java -Dapp.site.name=MAIN -jar target/quartz-active-site-demo.jar
```
**Terminal B — HOT_DR (passive):**
```bash
java -Dapp.site.name=HOT_DR -jar target/quartz-active-site-demo.jar
```

### Expected output

Terminal A (MAIN) — starts firing:
```
10:00:00 INFO  SiteAwareSchedulerWatchdog - Watchdog started for site 'MAIN', polling every 5s
10:00:00 WARN  SiteAwareSchedulerWatchdog - Site 'MAIN' ACTIVE  -> scheduler STARTED
10:00:00 INFO  HelloJob - >>> HelloJob FIRED  |  site=MAIN  |  quartzInstanceId=hostA1700000000000
10:00:10 INFO  HelloJob - >>> HelloJob FIRED  |  site=MAIN  |  quartzInstanceId=hostA1700000000000
```
Terminal B (HOT_DR) — stays idle, never fires:
```
10:00:00 INFO  SiteAwareSchedulerWatchdog - Watchdog started for site 'HOT_DR', polling every 5s
(no HelloJob lines — scheduler is in stand-by)
```

## 15. Test the failover

In `psql`, flip the flag (the partial unique index forces you to clear MAIN first):
```sql
UPDATE app_sites SET is_active = false WHERE name = 'MAIN';
UPDATE app_sites SET is_active = true  WHERE name = 'HOT_DR';
```
Within ~5s (one poll):
- Terminal A logs `Site 'MAIN' PASSIVE -> scheduler STOOD DOWN` and stops firing.
- Terminal B logs `Site 'HOT_DR' ACTIVE -> scheduler STARTED` and begins firing `HelloJob`.

Flip it back and it returns to A. Kill the active instance entirely (Ctrl+C) and the other one takes
over on its next poll once you point `is_active` at it.

### Cross-check in the database
```sql
-- both instances check in to the cluster:
SELECT instance_name, last_checkin_time FROM qrtz_scheduler_state;
-- only the ACTIVE instance appears here while a job is firing:
SELECT instance_name, trigger_name, state FROM qrtz_fired_triggers;
```

## 16. Why each design choice

| Choice | Reason |
|--------|--------|
| Watchdog on a plain `ScheduledExecutorService`, not a Quartz job | `standby()` halts all triggers; a Quartz-based poller could never restart the scheduler. |
| `autoStartup=false` | The scheduler must boot idle so a passive instance never fires during the startup window. The watchdog is the single authority. |
| `standby()` (not `shutdown()`) | Reversible — `start()` resumes it. `shutdown()` is terminal. |
| Clustered JDBC job store | Both instances share one set of jobs/triggers; the store also prevents double-firing if both were ever active at once. |
| `is_active` in a shared table + partial unique index | Single source of truth for "who runs", enforced to at most one active site. |
| `try/catch` swallowing everything in `tick()` | An uncaught exception permanently kills `scheduleWithFixedDelay`; on a DB blip we keep the current state (fail-safe). |
| Site name via `-Dapp.site.name` | Lets two instances differ without separate config files; in production bake it into each site's config. |

## 17. Troubleshooting

| Symptom | Fix |
|---------|-----|
| `Table "QRTZ_LOCKS" not found` / delegate errors | Run `1_quartz_tables_postgres.sql`; confirm `tablePrefix=QRTZ_` matches the table names. |
| Both instances fire the job | Both sites are `is_active=true`. The partial unique index should prevent it — re-run `2_app_sites.sql`. |
| Neither instance fires | No site is active, or `-Dapp.site.name` doesn't match a `name` in `app_sites`. Check spelling/case. |
| `Couldn't get connection ... c3p0` | Wrong DB URL/credentials in `quartz.properties`, or PostgreSQL not running. |
| Job fires ~1 interval late after activation | Expected — the trigger fires on its schedule after `start()`; tune `repeatInterval`/misfire policy. |
| Clustering warning about clocks | Keep both instances' clocks in sync (they coordinate via timestamps). |

---

# PART C — Adapting the demo to a production codebase (Hibernate / Oracle example)

The demo uses a raw `JdbcTemplate` for the control table. A real Spring app usually already has a
Hibernate `SessionFactory` and a DAO/Business-Service layer. The mapping below shows the equivalent
artifacts from a production app (the NJM codebase, Oracle). Adapt packages/paths to your app.

## 18. Control table (Oracle DDL)

```sql
CREATE TABLE NJM_QRTZ_SITES (
    ID        NUMBER        NOT NULL,
    NAME      VARCHAR2(50)  NOT NULL,
    IS_ACTIVE NUMBER(1)     DEFAULT 0 NOT NULL,
    CONSTRAINT PK_NJM_QRTZ_SITES  PRIMARY KEY (ID),
    CONSTRAINT UQ_NJM_QRTZ_SITES_NAME UNIQUE (NAME)
);
CREATE SEQUENCE SEQ_NJM_QRTZ_SITES START WITH 1 INCREMENT BY 1 NOCACHE;

INSERT INTO NJM_QRTZ_SITES (ID, NAME, IS_ACTIVE) VALUES (SEQ_NJM_QRTZ_SITES.NEXTVAL, 'MAIN',   1);
INSERT INTO NJM_QRTZ_SITES (ID, NAME, IS_ACTIVE) VALUES (SEQ_NJM_QRTZ_SITES.NEXTVAL, 'HOT_DR', 0);
COMMIT;
```
> Optional hardening (recommended): a DB trigger/constraint enforcing **at most one** `IS_ACTIVE=1`
> so a bad UPDATE can't make two sites active simultaneously.

## 19. Per-site config property

```properties
# MAIN deployments
deployment.quartz.site.name=MAIN
# HOT DR deployment
deployment.quartz.site.name=HOT_DR
```
The value **must exactly match** a `NAME` in the control table. If both sites deploy from the same
filtered artifact, supply the name per box instead (`-Ddeployment.quartz.site.name=HOT_DR` or an
app-server env var) and let the placeholder fall back to it.

## 20. Entity + Hibernate mapping

`NjmQrtzSite.java`
```java
package com.esrinea.njm.model.entities.common.scheduling;

import com.esrinea.njm.model.entities.resources.Entity;

public class NjmQrtzSite extends Entity {
    private static final long serialVersionUID = 1L;
    private String  name;
    private Boolean active;

    public NjmQrtzSite() {}
    public String  getName()          { return name; }
    public void    setName(String n)  { this.name = n; }
    public Boolean getActive()        { return active; }
    public void    setActive(Boolean a){ this.active = a; }
}
```

`NjmQrtzSite.hbm.xml`
```xml
<?xml version="1.0"?>
<!DOCTYPE hibernate-mapping PUBLIC "-//Hibernate/Hibernate Mapping DTD 3.0//EN"
"http://www.hibernate.org/dtd/hibernate-mapping-3.0.dtd">
<hibernate-mapping>
    <class name="com.esrinea.njm.model.entities.common.scheduling.NjmQrtzSite"
           entity-name="NjmQrtzSite" table="NJM_QRTZ_SITES">
        <id name="id" type="string">
            <column name="ID" />
            <generator class="com.esrinea.njm.business.core.hibernateUtil.CustomSequenceGenerator">
                <param name="sequence_name">SEQ_NJM_QRTZ_SITES</param>
            </generator>
        </id>
        <property name="name" type="string">
            <column name="NAME" not-null="true" />
        </property>
        <property name="active" type="boolean">
            <column name="IS_ACTIVE" precision="1" scale="0" not-null="true" />
        </property>
    </class>
</hibernate-mapping>
```

Register the mapping with the `SessionFactory` (add to `hibernate.cfg.xml`):
```xml
<mapping resource="com/esrinea/njm/model/entities/common/schedule/NjmQrtzSite.hbm.xml" />
```

## 21. DAO + Business Service (read the active flag)

**DAO** — return whether a site name is currently active:
```java
public interface NjmQrtzSitesDAO {
    boolean isSiteActive(String siteName) throws ModelException;
}

public class NjmQrtzSitesDAOImpl implements NjmQrtzSitesDAO {
    private HibernateTemplate hibernateTemplate;

    @Override
    public boolean isSiteActive(final String siteName) throws ModelException {
        Long count = getHibernateTemplate().execute(session -> {
            Query<Long> q = session.createNativeQuery(
                "SELECT COUNT(*) FROM NJM_QRTZ_SITES WHERE NAME = :siteName AND IS_ACTIVE = 1");
            q.setParameter("siteName", siteName);
            return ((Number) q.getSingleResult()).longValue();
        });
        return count != null && count > 0;
    }
    public HibernateTemplate getHibernateTemplate() { return hibernateTemplate; }
    public void setHibernateTemplate(HibernateTemplate h) { this.hibernateTemplate = h; }
}
```
> No caching — the watchdog polls frequently and wants fresh reads. No `@Transactional` needed for a
> pure read.

**BS** — thin delegate:
```java
public interface NjmQrtzSitesBS { boolean isSiteActive(String siteName) throws BusinessException; }

public class NjmQrtzSitesBSImpl implements NjmQrtzSitesBS {
    private NjmQrtzSitesDAO njmQrtzSitesDAO;
    @Override public boolean isSiteActive(String siteName) throws BusinessException {
        return njmQrtzSitesDAO.isSiteActive(siteName);
    }
    public void setNjmQrtzSitesDAO(NjmQrtzSitesDAO d) { this.njmQrtzSitesDAO = d; }
}
```

## 22. Watchdog + Spring wiring (production)

The watchdog is identical in spirit to the demo — a plain bean with its own thread, injected with the
BS instead of a raw DAO. Wiring:

```xml
<!-- DAO + BS (place in an already-imported *-services.xml) -->
<bean id="njmQrtzSitesDAO"
      class="com.esrinea.njm.model.daos.scheduling.NjmQrtzSitesDAOImpl">
    <property name="hibernateTemplate" ref="hibernateTemplate"/>
</bean>
<bean id="njmQrtzSitesBS"
      class="com.esrinea.njm.business.services.scheduling.NjmQrtzSitesBSImpl">
    <property name="njmQrtzSitesDAO" ref="njmQrtzSitesDAO"/>
</bean>

<!-- Watchdog -->
<bean id="quartzSiteWatchdog"
      class="com.esrinea.njm.utilities.scheduling.QuartzSiteWatchdog"
      init-method="init" destroy-method="stop"
      depends-on="schedFactoryBean, njmQrtzSitesBS">
    <property name="scheduler"           ref="schedFactoryBean"/>
    <property name="njmQrtzSitesBS"      ref="njmQrtzSitesBS"/>
    <property name="siteName"            value="${deployment.quartz.site.name}"/>
    <property name="pollIntervalSeconds" value="15"/>
</bean>

<!-- Hand scheduler control to the watchdog: do NOT auto-start -->
<bean id="schedFactoryBean"
      class="org.springframework.scheduling.quartz.SchedulerFactoryBean" lazy-init="false">
    <property name="autoStartup" value="false"/>                     <!-- was true -->
    <property name="waitForJobsToCompleteOnShutdown" value="true"/>
    <!-- ...existing taskExecutor / schedulerName / configLocation... -->
</bean>
```

## 23. Verification checklist (production)

1. **Build** the entity/mapping/DAO/BS; confirm Hibernate boots with the new `<mapping>` (no
   `MappingException`).
2. **DB**: run DDL; `SELECT * FROM NJM_QRTZ_SITES` shows `MAIN=1, HOT_DR=0`.
3. **Active path**: start with `deployment.quartz.site.name=MAIN`. Log shows "STARTED";
   `isInStandbyMode()` is false; jobs fire (check next-fire times advancing or `QRTZ_*_FIRED_TRIGGERS`
   rows).
4. **Stand-down**: `UPDATE ... SET IS_ACTIVE=0 WHERE NAME='MAIN'; COMMIT;` → within ~1 interval log
   shows "STOOD DOWN" and firing stops.
5. **Failover**: set `HOT_DR=1`, start a second instance with `...site.name=HOT_DR`; confirm it fires
   and MAIN is idle — exactly one site firing at a time.
6. **Fail-safe**: point the app at a briefly-down DB; confirm the watchdog logs an error and does
   **not** change scheduler state.

## 24. File/artifact checklist (production example)

| Layer | Artifact |
|-------|----------|
| DB | `NJM_QRTZ_SITES` table + `SEQ_NJM_QRTZ_SITES` sequence + seed rows |
| Config | `deployment.quartz.site.name` in `deployment.properties` + every `deployment-<env>.properties` |
| Entity | `com.esrinea.njm.model.entities.common.scheduling.NjmQrtzSite` |
| Mapping | `NjmQrtzSite.hbm.xml` + `<mapping>` line in `hibernate.cfg.xml` |
| DAO | `com.esrinea.njm.model.daos.scheduling.NjmQrtzSitesDAO(Impl)` |
| BS | `com.esrinea.njm.business.services.scheduling.NjmQrtzSitesBS(Impl)` |
| Watchdog | `com.esrinea.njm.utilities.scheduling.QuartzSiteWatchdog` |
| Wiring | beans in `scheduling-services.xml` (DAO/BS) + `quartz-services.xml` (watchdog); `autoStartup=false` on `schedFactoryBean` |

---

*Demo versions: Java 8 · Spring 4.3.3.RELEASE · Quartz 2.2.3 · PostgreSQL JDBC 42.2.27 · slf4j/log4j 1.2.
Production reference (NJM): Spring 4.3.3.RELEASE, Quartz 2.2.3, Hibernate 5, Java 1.8, Oracle,
clustered `JobStoreTX` (prefix `QRTZ_PRD_`).*
