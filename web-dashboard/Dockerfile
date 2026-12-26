# Stage 1: Dependencies
FROM node:20-alpine AS deps
RUN apk add --no-cache libc6-compat
WORKDIR /app

COPY package.json pnpm-lock.yaml pnpm-workspace.yaml ./
RUN npm install -g pnpm@12.3.4 && pnpm install --frozen-lockfile

# Stage 2: Build
FROM node:20-alpine AS builder
WORKDIR /app
COPY --from=deps /app/node_modules ./node_modules
COPY . .

ENV NEXT_TELEMETRY_DISABLED=1
ENV BUILD_STANDALONE=true
ARG NEXT_PUBLIC_DISCORD_CLIENT_ID=""
ARG NEXT_PUBLIC_DEMO_SERVER_ADDRESS=""
ARG NEXT_PUBLIC_DEMO_DISCORD_URL=""
ARG NEXT_PUBLIC_PLUGIN_WSS_URL=""
ENV NEXT_PUBLIC_DISCORD_CLIENT_ID=$NEXT_PUBLIC_DISCORD_CLIENT_ID
ENV NEXT_PUBLIC_DEMO_SERVER_ADDRESS=$NEXT_PUBLIC_DEMO_SERVER_ADDRESS
ENV NEXT_PUBLIC_DEMO_DISCORD_URL=$NEXT_PUBLIC_DEMO_DISCORD_URL
ENV NEXT_PUBLIC_PLUGIN_WSS_URL=$NEXT_PUBLIC_PLUGIN_WSS_URL
RUN npm install -g pnpm@12.3.4 && pnpm build

# Stage 3: Runtime
FROM node:20-alpine AS runner
WORKDIR /app

ENV NODE_ENV=production
ENV NEXT_TELEMETRY_DISABLED=1
ENV PORT=3000
ENV HOSTNAME="0.0.0.0"

RUN addgroup --system --gid 10001 nodejs && \
    adduser --system --uid 10001 nextjs

# Set correct permissions for Next.js cache and runtime
COPY --from=builder /app/public ./public
COPY --from=builder --chown=nextjs:nodejs /app/.next/standalone ./
COPY --from=builder --chown=nextjs:nodejs /app/.next/static ./.next/static

USER nextjs
EXPOSE 3000

CMD ["node", "server.js"]
