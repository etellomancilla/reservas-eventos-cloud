# Frontend de la tienda: HTML + JavaScript + MSAL (inicio de sesión con Azure AD B2C), servido por nginx.
# MSAL se descarga desde npm al construir la imagen (versión fija) para no versionar código de terceros.
FROM node:22-alpine AS msal
WORKDIR /msal
RUN npm install --no-audit --no-fund @azure/msal-browser@3.30.0

FROM nginx:1.27-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY 40-config.sh /docker-entrypoint.d/40-config.sh
COPY public/ /usr/share/nginx/html/
COPY --from=msal /msal/node_modules/@azure/msal-browser/lib/msal-browser.min.js /usr/share/nginx/html/msal-browser.min.js
RUN chmod 755 /docker-entrypoint.d/40-config.sh
EXPOSE 80
