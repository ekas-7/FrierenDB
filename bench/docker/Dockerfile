# Build tools and cached dependencies only. The engine source is deliberately left out of the final
# stage: it contains the solutions of tasks that remove a feature.
FROM maven@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS deps
WORKDIR /warm
COPY . .
RUN mvn -B -q test -Dtest=ValueTest,ReplTest -Dsurefire.failIfNoSpecifiedTests=false

FROM maven@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320
COPY --from=deps /root/.m2 /root/.m2
WORKDIR /work
