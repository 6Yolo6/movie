FROM node:22-bookworm-slim

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates openssl chromium \
    && apt-get upgrade -y \
    && rm -rf /var/lib/apt/lists/*

RUN npm install -g tencent-channel-cli@1.0.10

WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --omit=dev
COPY index.mjs security.mjs publish-task.mjs publish-qq.mjs ./
COPY weibo-web.mjs ./
COPY poster.mjs share-check.mjs tieba.mjs tieba-publication.mjs ./
COPY weibo-sso-login.mjs tieba-sso-login.mjs ./
COPY service-activity.mjs ./

ENV NODE_OPTIONS="--max-old-space-size=256" MALLOC_ARENA_MAX=2

RUN mkdir -p /data/tieba-accounts /data/qq-accounts /data/weibo && chown -R node:node /app /data && chmod 700 /data/tieba-accounts
USER node
EXPOSE 8093
CMD ["node", "index.mjs"]
