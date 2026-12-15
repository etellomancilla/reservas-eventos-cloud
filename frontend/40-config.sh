#!/bin/sh
# Genera /config.js con la configuración pública de Azure AD B2C (no contiene secretos).
set -eu
check() { # nombre valor patrón
  printf '%s' "$2" | grep -Eq "$3" || { echo "Variable $1 inválida o vacía" >&2; exit 1; }
}
check B2C_TENANT_NAME "${B2C_TENANT_NAME:-}" '^[a-z0-9-]{3,60}$'
check B2C_POLICY "${B2C_POLICY:=B2C_1_signupsignin}" '^[A-Za-z0-9_]{3,80}$'
check SPA_CLIENT_ID "${SPA_CLIENT_ID:-}" '^[0-9a-fA-F-]{36}$'
check B2C_API_URI "${B2C_API_URI:-}" '^https://[A-Za-z0-9./_-]+$'
[ -z "${API_BASE:=}" ] || check API_BASE "$API_BASE" '^https?://[A-Za-z0-9.:/_-]+$'
cat > "${CONFIG_OUT:-/usr/share/nginx/html/config.js}" <<JS
window.TIENDA_CONFIG = {
  tenantName: "$B2C_TENANT_NAME",
  policy: "$B2C_POLICY",
  clientId: "$SPA_CLIENT_ID",
  scopes: ["$B2C_API_URI/Eventos.Leer", "$B2C_API_URI/Compras.Crear"],
  apiBase: "$API_BASE"
};
JS
echo "config.js generado para el tenant $B2C_TENANT_NAME ($B2C_POLICY)"
