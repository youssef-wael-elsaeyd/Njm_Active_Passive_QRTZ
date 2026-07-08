# =====================================================================
# Multi-stage build for a single site instance.
# The site is chosen at build time via --build-arg SITE_PROFILE / JAR_NAME:
#   siteA:  SITE_PROFILE=siteA  JAR_NAME=siteA   (app.site.name=SITE_A)
#   siteB:  SITE_PROFILE=siteB  JAR_NAME=siteB   (app.site.name=SITE_B)
# docker-compose.sites.yml passes these for each service.
# =====================================================================

# ---- build stage: produce the site-specific jar ----
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /workspace

# Cache dependencies first (only re-runs when pom.xml changes).
COPY pom.xml .
RUN mvn -q -B -DskipTests dependency:go-offline

# Build the requested site profile -> target/${JAR_NAME}.jar
COPY src ./src
ARG SITE_PROFILE=siteA
RUN mvn -q -B -DskipTests -P${SITE_PROFILE} package

# ---- runtime stage: slim JRE with just the jar ----
FROM eclipse-temurin:17-jre
WORKDIR /app
ARG JAR_NAME=siteA
COPY --from=build /workspace/target/${JAR_NAME}.jar app.jar

# Actuator health endpoint.
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
