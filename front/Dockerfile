# Stage 1: build the SPA (Vite defaults shown — adjust output dir per framework)
FROM node:22-alpine AS build
WORKDIR /app
COPY package*.json ./
RUN npm ci
COPY . .
# Vite inlines env vars at build time, so the API base URL is a build arg, not runtime config
ARG VITE_API_URL=/api
ENV VITE_API_URL=$VITE_API_URL
RUN npm run build

# Stage 2: serve the static build with nginx
FROM nginx:stable-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
# Reloads nginx when the renewed Let's Encrypt cert lands (see cert-reload.sh).
# sed strips CRLF in case the file was checked out on Windows.
COPY cert-reload.sh /docker-entrypoint.d/40-cert-reload.sh
RUN sed -i 's/\r$//' /docker-entrypoint.d/40-cert-reload.sh \
 && chmod +x /docker-entrypoint.d/40-cert-reload.sh
COPY --from=build /app/dist /usr/share/nginx/html
