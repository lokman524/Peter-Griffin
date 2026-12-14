# syntax=docker/dockerfile:1

# Build stage: install deps and produce the static bundle
FROM node:22-slim AS build
WORKDIR /app

# Copy manifests first so dependency layers cache independently of source edits
COPY package*.json ./
RUN npm ci

COPY . .
RUN npm run build

# Runtime stage: nginx serves the bundle and proxies /api to the backend
FROM nginx:1.27-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
