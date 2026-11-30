FROM node:22-alpine AS build

ENV CI=true
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci

COPY . .
RUN npm run build -- --configuration production,docker

FROM nginx:alpine

COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist/interface-e2g/browser/ /usr/share/nginx/html/

EXPOSE 80
