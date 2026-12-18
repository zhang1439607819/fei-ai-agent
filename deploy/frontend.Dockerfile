# syntax=docker/dockerfile:1
FROM node:22-bookworm-slim AS build
WORKDIR /web
COPY fei-ai-agent-frontend/package*.json ./
RUN npm ci
COPY fei-ai-agent-frontend/ ./
ARG VITE_API_BASE_URL=/api
ENV VITE_API_BASE_URL=${VITE_API_BASE_URL}
RUN npm run build

FROM nginx:stable-alpine
COPY --from=build /web/dist /usr/share/nginx/html
COPY deploy/nginx.conf.template /etc/nginx/templates/default.conf.template
ENV BACKEND_ORIGIN=http://backend:8123
EXPOSE 80
