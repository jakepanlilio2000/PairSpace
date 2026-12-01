# syntax=docker/dockerfile:1
# PairSpace zero-knowledge relay — runtime plus one file, no npm install, no build stage.
FROM node:20-alpine
ENV NODE_ENV=production
WORKDIR /app
COPY server.mjs contract/ ./
USER node
EXPOSE 8080
ENV PORT=8080 HOST=0.0.0.0 MAX_TTL_SECONDS=604800
HEALTHCHECK --interval=30s --timeout=3s --start-period=5s \
  CMD node -e "fetch('http://127.0.0.1:'+(process.env.PORT||8080)+'/v1/sync/health').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"
CMD ["node","server.mjs"]
