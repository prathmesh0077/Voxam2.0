FROM docker.io/library/node:22-bookworm-slim AS frontend
WORKDIR /src/frontend
COPY frontend/package*.json ./
RUN npm ci
COPY frontend/ ./
RUN npm test && npm run build

FROM docker.io/library/maven:3.9-eclipse-temurin-21 AS backend
WORKDIR /src/backend
COPY backend/ ./
COPY --from=frontend /src/frontend/dist /src/frontend/dist
RUN mvn -B package

FROM docker.io/library/eclipse-temurin:21-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends \
    bubblewrap python3 util-linux poppler-utils tesseract-ocr tesseract-ocr-eng \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=backend /src/backend/target/voxam-*.jar /app/voxam.jar
ENV SERVER_ADDRESS=0.0.0.0 VOXAM_DATA_DIR=/data SERVER_SERVLET_SESSION_COOKIE_SECURE=true
ENTRYPOINT ["java", "-jar", "/app/voxam.jar"]
