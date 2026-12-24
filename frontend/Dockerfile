# Web image: the built React app served by Caddy, which also spreads /api and /ws across the two backends.
# One origin for the browser, so the session cookie and CSRF cookie work without CORS.

FROM node:26-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build

FROM caddy:2-alpine
COPY Caddyfile /etc/caddy/Caddyfile
COPY --from=build /app/dist /srv
