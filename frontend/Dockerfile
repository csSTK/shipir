# syntax=docker/dockerfile:1

FROM node:26.15.1-alpine AS build
WORKDIR /app
# pnpm version is taken from "packageManager" in package.json.
# Node 25+ images no longer bundle corepack, so install it from npm first.
RUN npm install -g corepack@0.37.0
RUN corepack enable
COPY package.json pnpm-lock.yaml pnpm-workspace.yaml ./
RUN pnpm install --frozen-lockfile
COPY . .
RUN pnpm build

FROM nginxinc/nginx-unprivileged:1.31.7-alpine
# Pick up Alpine security fixes the base image tag does not contain yet. release.yml passes a new value
# for every run, so the layer cache never serves old packages to a later release.
ARG APK_CACHE_BUST=local
USER root
RUN apk upgrade --no-cache
USER 101
# envsubst renders /etc/nginx/templates/*.template into /etc/nginx/conf.d at start
ENV BACKEND_URL=http://backend:8080
# Docker's embedded DNS; override outside Docker
ENV NGINX_RESOLVER=127.0.0.11
# Largest request body the upload endpoints accept (other /api routes get 8m); keep at least spring.servlet.multipart.max-request-size (checked by check-upload-limit.sh)
ENV SHIPIR_MAX_UPLOAD_SIZE=201m
# "true" when users reach Shipir over HTTPS (reverse proxy): sends Strict-Transport-Security
ENV SHIPIR_HTTPS=false
COPY nginx/default.conf.template /etc/nginx/templates/default.conf.template
COPY nginx/security-headers.inc.template /etc/nginx/templates/security-headers.inc.template
COPY nginx/api-proxy.inc.template /etc/nginx/templates/api-proxy.inc.template
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 8080
