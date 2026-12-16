# syntax=docker/dockerfile:1
FROM eclipse-temurin:21.0.13.1_2-jdk@sha256:cc9c4fb30bc63de16c227ac3c69f237a10537449ed7ab29fae21c6441470f69c AS build
WORKDIR /app
COPY gradlew .
COPY gradle gradle
COPY build.gradle settings.gradle ./
RUN chmod +x gradlew
COPY src src
RUN ./gradlew bootJar --no-daemon

FROM eclipse-temurin:21-jre@sha256:d77e090ae1f6970c047b443c6f0a6c1358b0426d44432bb5a7753408cd43de0d
# Marks images whose purchase consent check accepts an earlier consent when no
# later in-force revision requires reconsent. deploy/deploy.sh refuses images
# without it once the purchase terms 1.1 revision is in force.
LABEL agency.sairo.purchase-consent-rule="reconsent-aware"
LABEL agency.sairo.launch-access-gate="v1"
LABEL agency.sairo.db-runtime-split="v1"
LABEL agency.sairo.tos-1-2-notice-guard="true"
LABEL agency.sairo.runtime-schema-through="103"
# This container starts Java directly; the base image's Pebble supervisor is unused.
# Build Java's truststore from the system roots so retired roots are removed from both.
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && apt-get install -y --only-upgrade --no-install-recommends \
      libkrb5support0 libkrb5-3 libk5crypto3 libgssapi-krb5-2 libexpat1 perl-base \
      libsqlite3-0 libsasl2-2 libsasl2-modules-db ca-certificates libnghttp2-14 \
      openssl libssl3t64 openssl-provider-legacy \
      libc-bin libc-gconv-modules-extra libc6 locales \
      bsdutils libblkid1 libmount1 libsmartcols1 libuuid1 login mount util-linux \
      passwd libzstd1 gcc-16-base libgcc-s1 libstdc++6 tar \
    && for package_name in gcc-16-base libgcc-s1 libstdc++6; do \
      dpkg --compare-versions "$(dpkg-query -W -f='${Version}' "${package_name}")" ge 16-20260322-1ubuntu1.1 || exit 1; \
    done \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' tar)" ge 1.35+dfsg-4ubuntu0.5 \
    && for package_name in libc-bin libc-gconv-modules-extra libc6 locales; do \
      dpkg --compare-versions "$(dpkg-query -W -f='${Version}' "${package_name}")" ge 2.43-2ubuntu2.8 || exit 1; \
    done \
    && for package_name in libkrb5support0 libkrb5-3 libk5crypto3 libgssapi-krb5-2; do \
      dpkg --compare-versions "$(dpkg-query -W -f='${Version}' "${package_name}")" ge 1.22.1-2ubuntu4.3 || exit 1; \
    done \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' libexpat1)" ge 2.7.4-1ubuntu0.3 \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' perl-base)" ge 5.40.1-7ubuntu0.4 \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' libsqlite3-0)" ge 3.46.1-9ubuntu0.5 \
    && for package_name in libsasl2-2 libsasl2-modules-db; do \
      dpkg --compare-versions "$(dpkg-query -W -f='${Version}' "${package_name}")" ge 2.1.28+dfsg1-9ubuntu3.1 || exit 1; \
    done \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' ca-certificates)" ge 20261130ubuntu0.26.04.1 \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' libnghttp2-14)" ge 1.68.0-2ubuntu0.3 \
    && for package_name in openssl libssl3t64 openssl-provider-legacy; do \
      dpkg --compare-versions "$(dpkg-query -W -f='${Version}' "${package_name}")" ge 3.5.5-1ubuntu3.8 || exit 1; \
    done \
    && for package_name in libblkid1 libmount1 libsmartcols1 libuuid1 mount util-linux; do \
      dpkg --compare-versions "$(dpkg-query -W -f='${Version}' "${package_name}")" ge 2.41.3-3ubuntu2.4 || exit 1; \
    done \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' bsdutils)" ge 1:2.41.3-3ubuntu2.4 \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' login)" ge 1:4.16.0-2+really2.41.3-3ubuntu2.4 \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' passwd)" ge 1:4.17.4-2ubuntu3.1 \
    && dpkg --compare-versions "$(dpkg-query -W -f='${Version}' libzstd1)" ge 1.5.7+dfsg-3ubuntu0.1 \
    && trust extract --overwrite --format=java-cacerts --filter=ca-anchors \
      --purpose=server-auth "${JAVA_HOME}/lib/security/cacerts" \
    && chmod 644 "${JAVA_HOME}/lib/security/cacerts" \
    && rm -f /usr/bin/pebble \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system sairo \
    && useradd --system --gid sairo --no-create-home --shell /usr/sbin/nologin sairo
WORKDIR /app
COPY --from=build /app/build/libs/*.jar app.jar
COPY deploy/db-runtime/ /app/runtime-grants/
RUN chown sairo:sairo /app/app.jar \
    && mkdir -p /var/sairo/bootstrap \
    && chown sairo:sairo /var/sairo/bootstrap \
    && chmod 700 /var/sairo/bootstrap
USER sairo
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
