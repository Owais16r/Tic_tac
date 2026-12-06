FROM eclipse-temurin:17-jdk AS build
WORKDIR /app
COPY src src
RUN mkdir out \
 && find src/main/java -name '*.java' > sources.txt \
 && javac --release 17 -encoding UTF-8 -d out @sources.txt

FROM eclipse-temurin:17-jre
WORKDIR /app
RUN useradd --system --uid 10001 --home-dir /app app \
 && mkdir -p /app/data && chown app /app/data
COPY --from=build /app/out out
COPY web web
ENV PORT=5000 DATA_DIR=/app/data TRUST_PROXY=true
VOLUME /app/data
EXPOSE 5000
USER app
CMD ["java", "-cp", "out", "tictactoe.Main"]
