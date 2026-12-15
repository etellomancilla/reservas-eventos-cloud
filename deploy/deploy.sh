#!/usr/bin/env bash
# Ejecutado como root por SSM. Uso: bash deploy.sh USUARIO_DOCKER SHA_COMMIT
set -euo pipefail
docker_user=${1:?Falta usuario Docker Hub}
image_tag=${2:?Falta SHA del commit}
[[ "$docker_user" =~ ^[a-z0-9][a-z0-9_-]*$ ]]
[[ "$image_tag" =~ ^[0-9a-f]{40}$ ]]
test -f /opt/reservas/app.env
# Spring Security valida los JWT de Azure AD con estos GUID (ver README, sección Seguridad).
for key in AZURE_TENANT_ID AZURE_CLIENT_ID; do
  grep -Eq "^$key=[0-9a-fA-F-]{36}$" /opt/reservas/app.env || {
    echo "Falta $key en /opt/reservas/app.env"; exit 1; }
done
# RabbitMQ (usuario del contenedor) y Oracle Cloud (consumidor de la cola 1).
for key in RABBITMQ_DEFAULT_USER RABBITMQ_DEFAULT_PASS ORACLE_URL ORACLE_USER ORACLE_PASSWORD; do
  grep -Eq "^$key=.+" /opt/reservas/app.env || {
    echo "Falta $key en /opt/reservas/app.env"; exit 1; }
done
# Examen final: usuarios del frontend en Azure AD B2C (tienda-api / tienda-frontend) y
# credenciales propias del BFF (bff-servicio) para llamar a ms-reservas y ms-tickets.
for key in B2C_API_CLIENT_ID SPA_CLIENT_ID BFF_CLIENT_ID; do
  grep -Eq "^$key=[0-9a-fA-F-]{36}$" /opt/reservas/app.env || {
    echo "Falta $key en /opt/reservas/app.env"; exit 1; }
done
grep -Eq '^B2C_TENANT_NAME=[a-z0-9-]{3,60}$' /opt/reservas/app.env || {
  echo "Falta B2C_TENANT_NAME en /opt/reservas/app.env"; exit 1; }
grep -Eq '^B2C_API_URI=https://.+' /opt/reservas/app.env || {
  echo "Falta B2C_API_URI en /opt/reservas/app.env"; exit 1; }
grep -Eq '^BFF_CLIENT_SECRET=.+' /opt/reservas/app.env || {
  echo "Falta BFF_CLIENT_SECRET en /opt/reservas/app.env"; exit 1; }
test -f /opt/reservas/wallet/tnsnames.ora || {
  echo "Falta el wallet de Oracle en /opt/reservas/wallet (tnsnames.ora)"; exit 1; }
chown -R 10001:10001 /opt/reservas/wallet
chmod -R u+rwX,go-rwx /opt/reservas/wallet
# ms-mensajeria usa Oracle: sin las variables SPRING_DATASOURCE_* de PostgreSQL.
grep -v '^SPRING_DATASOURCE_' /opt/reservas/app.env > /opt/reservas/mensajeria.env
chmod 600 /opt/reservas/mensajeria.env
# El frontend solo recibe la configuración pública de B2C (sin contraseñas ni secretos).
grep -E '^(B2C_TENANT_NAME|B2C_POLICY|SPA_CLIENT_ID|B2C_API_URI|API_BASE)=' /opt/reservas/app.env \
  > /opt/reservas/frontend.env
chmod 600 /opt/reservas/frontend.env

# No basta con que exista la carpeta: debe estar sobre NFS/EFS.
mountpoint -q /mnt/efs
[[ "$(findmnt -n -o FSTYPE -T /mnt/efs)" == nfs* ]]
test -d /mnt/efs/tickets
docker network inspect reservas-net >/dev/null 2>&1 || docker network create reservas-net
docker volume inspect reservas-db >/dev/null 2>&1 || docker volume create reservas-db
docker volume inspect reservas-rabbitmq >/dev/null 2>&1 || docker volume create reservas-rabbitmq

# Descargar ambas imágenes antes de detener la versión anterior.
docker pull "$docker_user/ms-reservas:$image_tag"
docker pull "$docker_user/ms-tickets:$image_tag"
docker pull "$docker_user/ms-mensajeria:$image_tag"
docker pull "$docker_user/ms-bff:$image_tag"
docker pull "$docker_user/frontend:$image_tag"
if ! docker container inspect reservas-db >/dev/null 2>&1; then
  docker run -d --name reservas-db --restart unless-stopped \
    --network reservas-net --env-file /opt/reservas/app.env \
    --mount type=volume,source=reservas-db,target=/var/lib/postgresql/data \
    postgres:16
else
  docker start reservas-db >/dev/null
fi

db_ready=false
for attempt in $(seq 1 60); do
  if docker exec reservas-db pg_isready -U reservas -d reservas >/dev/null 2>&1; then
    db_ready=true
    break
  fi
  sleep 2
done
if [[ "$db_ready" != true ]]; then
  docker logs --tail 60 reservas-db
  exit 1
fi
docker exec reservas-db psql -U reservas -d reservas -v ON_ERROR_STOP=1 \
  -c 'CREATE SCHEMA IF NOT EXISTS reservas; CREATE SCHEMA IF NOT EXISTS tickets;'

# RabbitMQ en un contenedor Docker. 5672 solo dentro de reservas-net; 15672 = consola web.
if ! docker container inspect reservas-rabbitmq >/dev/null 2>&1; then
  docker run -d --name reservas-rabbitmq --hostname reservas-rabbitmq --restart unless-stopped \
    --network reservas-net -p 15672:15672 --env-file /opt/reservas/app.env \
    --mount type=volume,source=reservas-rabbitmq,target=/var/lib/rabbitmq \
    rabbitmq:3.13-management
else
  docker start reservas-rabbitmq >/dev/null
fi
rabbit_ready=false
for attempt in $(seq 1 60); do
  if docker exec reservas-rabbitmq rabbitmq-diagnostics -q check_port_connectivity >/dev/null 2>&1; then
    rabbit_ready=true
    break
  fi
  sleep 2
done
if [[ "$rabbit_ready" != true ]]; then
  docker logs --tail 60 reservas-rabbitmq
  exit 1
fi

remove_previous() {
  if docker container inspect "$1" >/dev/null 2>&1; then
    docker rm -f "$1"
  fi
}
remove_previous ms-reservas
docker run -d --name ms-reservas --restart unless-stopped \
  --network reservas-net -p 8081:8080 \
  --env-file /opt/reservas/app.env \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://reservas-db:5432/reservas \
  -e DB_SCHEMA=reservas \
  -e JAVA_TOOL_OPTIONS=-Xmx384m \
  --label "app.commit=$image_tag" \
  "$docker_user/ms-reservas:$image_tag"

wait_app() {
  local port=$1 name=$2
  for attempt in $(seq 1 90); do
    if curl -fsS --max-time 3 "http://localhost:$port/actuator/health" | grep -q '"status":"UP"'; then
      return 0
    fi
    sleep 2
  done
  docker logs --tail 80 "$name"
  return 1
}
wait_app 8081 ms-reservas

remove_previous ms-tickets
docker run -d --name ms-tickets --restart unless-stopped \
  --network reservas-net -p 8080:8080 \
  --env-file /opt/reservas/app.env \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://reservas-db:5432/reservas \
  -e DB_SCHEMA=tickets \
  -e RESERVAS_URL=http://ms-reservas:8080 \
  -e EFS_PATH=/app/efs \
  -e RABBITMQ_HOST=reservas-rabbitmq \
  -e JAVA_TOOL_OPTIONS=-Xmx384m \
  --mount type=bind,source=/mnt/efs/tickets,target=/app/efs \
  --label "app.commit=$image_tag" \
  "$docker_user/ms-tickets:$image_tag"
wait_app 8080 ms-tickets

remove_previous ms-mensajeria
docker run -d --name ms-mensajeria --restart unless-stopped \
  --network reservas-net -p 8082:8080 \
  --env-file /opt/reservas/mensajeria.env \
  -e RABBITMQ_HOST=reservas-rabbitmq \
  -e JAVA_TOOL_OPTIONS=-Xmx384m \
  --mount type=bind,source=/opt/reservas/wallet,target=/app/wallet,readonly \
  --label "app.commit=$image_tag" \
  "$docker_user/ms-mensajeria:$image_tag"
wait_app 8082 ms-mensajeria

# BFF del examen final: orquesta la cola compras.pendientes (Oracle Cloud para las compras).
remove_previous ms-bff
docker run -d --name ms-bff --restart unless-stopped \
  --network reservas-net -p 8084:8080 \
  --env-file /opt/reservas/mensajeria.env \
  -e RABBITMQ_HOST=reservas-rabbitmq \
  -e RESERVAS_URL=http://ms-reservas:8080 \
  -e TICKETS_URL=http://ms-tickets:8080 \
  -e JAVA_TOOL_OPTIONS=-Xmx384m \
  --mount type=bind,source=/opt/reservas/wallet,target=/app/wallet,readonly \
  --label "app.commit=$image_tag" \
  "$docker_user/ms-bff:$image_tag"
wait_app 8084 ms-bff

remove_previous frontend
docker run -d --name frontend --restart unless-stopped \
  --network reservas-net -p 8083:80 \
  --env-file /opt/reservas/frontend.env \
  --label "app.commit=$image_tag" \
  "$docker_user/frontend:$image_tag"
frontend_ready=false
for attempt in $(seq 1 30); do
  if curl -fsS --max-time 3 http://localhost:8083/config.js | grep -q TIENDA_CONFIG; then
    frontend_ready=true
    break
  fi
  sleep 2
done
if [[ "$frontend_ready" != true ]]; then
  docker logs --tail 60 frontend
  exit 1
fi
docker exec reservas-rabbitmq rabbitmqctl list_queues name messages

df -h /mnt/efs
docker exec ms-tickets df -h /app/efs
docker exec ms-tickets sh -c 'test -w /app/efs && grep " /app/efs " /proc/mounts'
docker inspect --format '{{.Name}} {{.Config.Image}} {{index .Config.Labels "app.commit"}}' ms-reservas ms-tickets ms-mensajeria ms-bff frontend
