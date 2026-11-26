# Chỉ đóng gói SERVER (5000 + 5001). Client là ứng dụng JavaFX desktop nên chạy trực tiếp trên máy, không đưa vào Docker.
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY . .
RUN mvn -q -B -pl server -am -DskipTests install \
 && mvn -q -B -pl server dependency:copy-dependencies -DoutputDirectory=/app/lib -DincludeScope=runtime \
 && cp server/target/server-*.jar /app/server.jar

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app /app
# Khóa riêng (server.p12) KHÔNG nằm trong image: mount lúc chạy (xem docker-compose.yml).
ENV CHAT_CERT_PATH=/app/certs/server.p12 STORAGE_DIR=/data/storage
EXPOSE 5000 5001
CMD ["java", "-cp", "/app/server.jar:/app/lib/*", "com.zalochat.server.ServerMain"]
