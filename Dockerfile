# One file for all services. Choose with: docker build --build-arg SERVICE=ledger-api .
# The first stage builds all of them, so three images need only one build.
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY . .
# "sh" because Git on Windows does not keep the executable bit.
RUN sh gradlew --no-daemon :ledger-api:bootJar :statement-service:bootJar :bank-simulator:bootJar
# Libraries and our own classes become separate layers. A new version then uploads about 100 kB instead of 80 MB.
RUN for service in ledger-api statement-service bank-simulator; do \
      java -Djarmode=tools -jar "$service/build/libs/$service.jar" extract --layers --destination "/app/$service" \
        && mv "/app/$service/application/$service.jar" "/app/$service/application/app.jar"; \
    done

# The second stage has no compiler, no source code and no Gradle.
FROM eclipse-temurin:25-jre
ARG SERVICE
WORKDIR /app
COPY --from=build /app/${SERVICE}/dependencies/ ./
COPY --from=build /app/${SERVICE}/spring-boot-loader/ ./
COPY --from=build /app/${SERVICE}/snapshot-dependencies/ ./
COPY --from=build /app/${SERVICE}/application/ ./
# A number, not a name, so that Kubernetes can check runAsNonRoot.
USER 10001:10001
# This form starts Java as process 1, so it receives the stop signal itself.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-jar", "app.jar"]
