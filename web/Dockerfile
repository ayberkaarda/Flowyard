# syntax=docker/dockerfile:1

# Built from the repository root (docker-compose.yml: context ., dockerfile web/Dockerfile): the dashboard uses the
# SDK in sdk/ts for YAML (ADR 0011). web/Dockerfile.dockerignore keeps the context to these two packages.

# ---- Build ----
FROM node:22-alpine AS build
WORKDIR /app
RUN npm install -g pnpm@12.8.1 --no-fund --no-audit
# Dependencies first, in a cached layer: a link: dependency does not install the linked package's own dependencies,
# so both packages are installed.
COPY sdk/ts/package.json sdk/ts/pnpm-lock.yaml sdk/ts/
COPY web/package.json web/pnpm-lock.yaml web/
RUN --mount=type=cache,id=pnpm-store,target=/root/.local/share/pnpm/store \
    cd sdk/ts && pnpm install --frozen-lockfile && cd ../../web && pnpm install --frozen-lockfile
COPY schema/workflow-definition.schema.json schema/
COPY sdk/ts sdk/ts
RUN cd sdk/ts && pnpm build
COPY web web
RUN cd web && pnpm build

# ---- Serve ----
# Pinned: nginx.conf needs `resolve` on upstream servers (open source nginx 1.27.3 or later).
FROM nginx:1.30.8-alpine
COPY web/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/web/dist /usr/share/nginx/html
EXPOSE 80
HEALTHCHECK --interval=30s --timeout=3s --retries=3 CMD wget -q -O /dev/null http://127.0.0.1/ || exit 1
