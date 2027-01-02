# Test fixture only: the official UBI9 runtime requires x86-64-v2.
# Copy the identical pinned Keycloak distribution onto the Java 25 runtime
# already qualified for this workspace's older CPU. No server code is changed.
FROM quay.io/keycloak/keycloak:26.8.4@sha256:d6fa62cdbf02f731d58ecc23d26dc90d3696a7bd839d6452189ad19b454bb165 AS distribution
FROM eclipse-temurin:25.0.5.1_2-jdk-resolute@sha256:0b7981c0306dc94e3ecb33daa687a2c0f6f9b8f47b099c0b5f808e2cd84ebbd2
COPY --from=distribution --chown=1000:1000 /opt/keycloak /opt/keycloak
ENV KC_RUN_IN_CONTAINER=true
USER 1000:1000
WORKDIR /opt/keycloak
EXPOSE 8443
ENTRYPOINT ["/opt/keycloak/bin/kc.sh"]
