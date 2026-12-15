# Sistema de Reservas de Eventos y Tickets

Backend Spring Boot con generación de PDF, almacenamiento temporal en **EFS**, subida automática a **S3** y despliegue en **EC2 con GitHub Actions**. Todos los endpoints se publican en **AWS API Gateway** y exigen un **JWT de Azure AD (Microsoft Entra ID)**, validado tanto por el Gateway como por **Spring Security**, con dos **App Roles** (descarga y gestión).

Cada operación de ticket se publica de forma asíncrona en **RabbitMQ** (contenedor Docker): la **cola 1** recibe los tickets correctos y la **cola 2** los que fallaron. Un endpoint consumidor lee la cola 1 y guarda los tickets en **Oracle Autonomous Database (Oracle Cloud)**.

Este repositorio contiene los microservicios, las pruebas y la configuración de despliegue. La guía de preparación y las evidencias de la evaluación se entregan por separado.

## Funcionalidades implementadas

- [x] Eventos, reservas, control de cupos y pagos simulados.
- [x] Generación de tickets PDF personalizados.
- [x] Escritura del PDF en EFS y subida automática a S3.
- [x] Subida explícita y reintento sin duplicar tickets.
- [x] Descarga de PDF y ZIP por usuario o evento.
- [x] Modificación del PDF y reemplazo en la misma clave S3.
- [x] Eliminación de archivos conservando el registro histórico.
- [x] Historial paginado por evento, usuario, fechas y estado.
- [x] Estadísticas de reservas, ventas e ingresos.
- [x] Verificación de integridad con SHA-256.
- [x] Dockerfiles, workflow, scripts EC2 y colección Postman.
- [x] Spring Security como resource server OAuth 2.0: JWT de Azure AD obligatorio en todos los endpoints.
- [x] API Gateway (HTTP API) con JWT Authorizer de Azure AD delante de ambos servicios.
- [x] Reenvío del token de ms-tickets a ms-reservas.
- [x] App Roles de Azure AD: `Tickets.Descarga` (solo descargas) y `Tickets.Gestion` (resto de endpoints).
- [x] RabbitMQ en Docker: productor Java (`TicketPublisher`) que publica en la cola 1 o, si el ticket falla, en la cola 2.
- [x] Consumidor Java (ms-mensajeria) que lee la cola 1 bajo demanda y guarda en Oracle Cloud (tabla `TICKETS_COLA`); lo que no puede guardar va a la cola 2 por dead-letter.

Los servicios implementados son **ms-reservas**, **ms-tickets** y **ms-mensajeria**.

## Arquitectura

```mermaid
flowchart LR
    P[Postman] -->|1. client credentials| AAD[Azure AD / Entra ID]
    AAD -->|2. JWT| P
    P -->|3. Bearer JWT| GW[API Gateway<br/>JWT Authorizer]
    GW -->|valida con JWKS| AAD
    GW --> IP[IP elástica EC2]
    IP --> R[ms-reservas :8081]
    IP --> T[ms-tickets :8080]
    T -->|REST + mismo JWT| R
    IP --> M[ms-mensajeria :8082]
    T -->|ticket OK| Q1[[RabbitMQ<br/>cola 1]]
    T -->|ticket con error| Q2[[RabbitMQ<br/>cola 2 errores]]
    Q1 -.->|dead-letter si no se puede guardar| Q2
    M -->|consume| Q1
    M --> O[(Oracle Cloud<br/>TICKETS_COLA)]
    R --> DB[(PostgreSQL)]
    T --> DB
    E[EFS] -->|NFS| H[EC2 /mnt/efs]
    H -->|Bind mount de tickets| C[Contenedor /app/efs]
    T -->|Genera PDF| C
    T -->|Sube PDF| S[(S3)]
    G[Push main] --> A[GitHub Actions]
    A --> D[Docker Hub]
    A -->|SSM Run Command| IP
```

**Doble montaje:** EFS se monta en `/mnt/efs` de EC2. Docker comparte `/mnt/efs/tickets` dentro de Tickets como `/app/efs`.

## Seguridad: Azure AD + API Gateway + Spring Security

1. Postman obtiene un token en `https://login.microsoftonline.com/{tenant}/oauth2/v2.0/token` (client credentials, scope `api://{clientId}/.default`).
2. API Gateway valida el JWT con su **JWT Authorizer** (emisor del tenant y audiencia = client ID). Sin token o con token inválido responde `401` sin llegar a EC2.
3. Cada microservicio vuelve a validar el JWT con Spring Security ([SecurityConfig](ms-tickets/src/main/java/cl/duoc/tickets/SecurityConfig.java)): firma con las claves públicas (JWKS) de Azure, expiración, emisor v1/v2 del tenant, `tid` y audiencia. Si alguien llama directo a la IP de EC2 sin token, también recibe `401`.
4. ms-tickets reenvía el mismo token cuando consulta a ms-reservas.

Solo `GET /actuator/health` es público, porque `deploy.sh` lo usa para comprobar el arranque.

| Variable | Valor |
|---|---|
| `AZURE_TENANT_ID` | ID de directorio (tenant) de Azure AD |
| `AZURE_CLIENT_ID` | ID de aplicación (cliente) de la app registrada |
| `AZURE_APP_ID_URI` | URI de id. de aplicación (tenant B2C: `https://<tenant>.onmicrosoft.com/<client-id>`) |
| `AZURE_ROLE_DESCARGA` / `AZURE_ROLE_GESTION` | Opcionales. Por defecto `Tickets.Descarga` y `Tickets.Gestion` |
| `RABBITMQ_DEFAULT_USER` / `RABBITMQ_DEFAULT_PASS` | Usuario del contenedor RabbitMQ (lo usan también los microservicios) |
| `ORACLE_URL` | `jdbc:oracle:thin:@<bd>_high?TNS_ADMIN=/app/wallet` |
| `ORACLE_USER` / `ORACLE_PASSWORD` | Usuario de Oracle Autonomous Database |

En EC2 se agregan a `/opt/reservas/app.env` y el wallet de Oracle se descomprime en `/opt/reservas/wallet`; `deploy.sh` se detiene si falta algo. En local se exportan antes de `scripts/run-local.sh`.

### Roles

| App Role | Endpoints permitidos |
|---|---|
| `Tickets.Descarga` | `GET /api/tickets/{id}/archivo`, `GET /api/tickets/descarga` |
| `Tickets.Gestion` | Todos los demás (eventos, reservas, tickets, mensajes) |

Un token sin el rol correcto recibe `403`. El API Gateway valida el token (emisor y audiencia); el rol lo exige Spring Security, porque el JWT Authorizer de HTTP API solo compara *scopes* y los tokens de aplicación traen el claim `roles`.

## Colas RabbitMQ

| Cola | Contenido |
|---|---|
| `tickets.cola1` | Tickets correctos: `GENERAR`, `MODIFICAR`, `SUBIR_S3`, `ELIMINAR` (resultado `OK`) |
| `tickets.cola2.errores` | Tickets fallidos (duplicado, reserva inexistente, datos inválidos, S3 caído) y mensajes que el consumidor rechazó |

- **Productor** ([TicketPublisher](ms-tickets/src/main/java/cl/duoc/tickets/TicketPublisher.java)): único componente que transmite a ambas colas, por el exchange `tickets.exchange`. Si la cola 1 no acepta el mensaje, lo envía a la cola 2.
- **Consumidor** ([ConsumidorService](ms-mensajeria/src/main/java/cl/duoc/mensajeria/ConsumidorService.java)): `POST /api/mensajes/procesar` lee la cola 1 con confirmación manual; guarda en Oracle y confirma (`ack`). Si falla, rechaza sin reencolar y RabbitMQ lo mueve a la cola 2 (`x-dead-letter-exchange = tickets.dlx`).
- La consola de RabbitMQ queda en `http://<IP_ELASTICA>:15672`.

### Rutas registradas en API Gateway

| Método | Ruta | Destino |
|---|---|---|
| POST | `/api/eventos` | ms-reservas :8081 |
| GET | `/api/eventos/{id}` | ms-reservas :8081 |
| GET | `/api/eventos/{id}/estadisticas` | ms-reservas :8081 |
| POST | `/api/reservas` | ms-reservas :8081 |
| GET | `/api/reservas/{id}` | ms-reservas :8081 |
| PATCH | `/api/reservas/{id}/estado` | ms-reservas :8081 |
| POST | `/api/tickets` | ms-tickets :8080 |
| GET | `/api/tickets` | ms-tickets :8080 |
| GET | `/api/tickets/descarga` | ms-tickets :8080 |
| GET | `/api/tickets/{id}` | ms-tickets :8080 |
| PUT | `/api/tickets/{id}` | ms-tickets :8080 |
| DELETE | `/api/tickets/{id}` | ms-tickets :8080 |
| POST | `/api/tickets/{id}/s3` | ms-tickets :8080 |
| GET | `/api/tickets/{id}/archivo` | ms-tickets :8080 |
| POST | `/api/mensajes/procesar` | ms-mensajeria :8082 |
| GET | `/api/mensajes` | ms-mensajeria :8082 |
| GET | `/api/mensajes/colas` | ms-mensajeria :8082 |
| GET | `/api/mensajes/errores` | ms-mensajeria :8082 |

Todas usan el JWT Authorizer `azure-ad`. Cada integración HTTP reescribe la ruta con `overwrite:path = $request.path`.

## Examen final: tienda de entradas (frontend + BFF + Azure AD B2C)

```
Navegador ── login (MSAL, código + PKCE) ──> Azure AD B2C (flujo B2C_1_signupsignin)
   │  token de usuario (aud = tienda-api, scp = Eventos.Leer Compras.Crear, jobTitle)
   ▼
API Gateway ── GET / y GET /{archivo} ──> frontend (nginx, EC2:8083)
            ── /api/bff/* (autorizador azure-b2c-usuarios) ──> ms-bff (EC2:8084)
                                                                 │ token de servicio bff-servicio
                                                                 ├─> ms-reservas / ms-tickets (S3)
                                                                 ├─> RabbitMQ compras.pendientes / compras.errores
                                                                 └─> Oracle Cloud (tabla COMPRAS)
```

| Endpoint del BFF | Permiso | Descripción |
|---|---|---|
| `GET /api/bff/me` | sesión iniciada | Nombre, correo, roles y permisos del usuario |
| `GET /api/bff/eventos` | `Eventos.Leer` | Eventos próximos con nombre, fecha, precio y cupos |
| `POST /api/bff/eventos` | rol `ADMIN` | Agregar evento |
| `POST /api/bff/compras` | `Compras.Crear` | **Productor**: `{eventoId, cantidad}` → 202 con el resumen (evento, entradas, precio unitario, total); guarda en Oracle y publica en `compras.pendientes` |
| `POST /api/bff/compras/procesar` | rol `ADMIN` | **Consumidor**: crea las reservas y entradas PDF; si falla revierte y la compra pasa a `compras.errores` |
| `GET /api/bff/compras` | `Compras.Crear` | Mis compras (`?todas=true` para ADMIN) |
| `GET /api/bff/compras/{id}/entradas` | `Compras.Crear` | ZIP con los PDF de la compra (desde S3) |
| `GET /api/bff/colas` | rol `ADMIN` | Mensajes en `compras.pendientes` y `compras.errores` |

Rol `ADMIN`: usuario de B2C cuyo atributo **Cargo** (`jobTitle`) es `ADMIN`; todos los demás son `CLIENTE`.

| Variable (app.env) | Valor |
|---|---|
| `B2C_TENANT_NAME` | Nombre del tenant B2C (sin `.onmicrosoft.com`) |
| `B2C_POLICY` | Opcional. Por defecto `B2C_1_signupsignin` |
| `B2C_API_CLIENT_ID` | ID de cliente de la app `tienda-api` |
| `B2C_API_URI` | URI de id. de aplicación de `tienda-api` |
| `SPA_CLIENT_ID` | ID de cliente de la app `tienda-frontend` |
| `BFF_CLIENT_ID` / `BFF_CLIENT_SECRET` | App `bff-servicio` (roles `Tickets.Gestion` y `Tickets.Descarga`) |

Scripts de base de datos Oracle: [db/oracle](db/oracle) (`01_tickets_cola.sql`, `02_compras.sql`, `03_consultas.sql`).

## Ejecutar en tu computador

Este modo usa **H2 persistente** y **S3 simulado en disco**. Permite probar las API antes de crear AWS; la evidencia real de EFS/S3 se obtiene en EC2.

### 1. Requisitos

- JDK 21 o superior compatible con Spring Boot 3.5.
- Git y Postman.
- Internet para descargar dependencias la primera vez.

Maven Wrapper ya está incluido. El proyecto compila para Java 21; Boot 3.5.16 admite Java 17–25. [Compatibilidad oficial](https://docs.spring.io/spring-boot/3.5/system-requirements.html).

### 2. Compilar y ejecutar las pruebas

Desde la raíz, en macOS/Linux:

```bash
chmod +x mvnw
./mvnw clean verify
```

En Windows usa `mvnw.cmd clean verify`.

### 3. Encender ambos servicios

En macOS/Linux:

```bash
export AZURE_TENANT_ID=<tenant-id> AZURE_CLIENT_ID=<client-id>
bash scripts/run-local.sh
```

Deja la terminal abierta. `Ctrl+C` detiene los servicios.

En Windows abre dos terminales, ambas desde la raíz:

```powershell
java -jar ms-reservas/target/ms-reservas-1.0.0.jar --spring.profiles.active=local
```

```powershell
java -jar ms-tickets/target/ms-tickets-1.0.0.jar --spring.profiles.active=local
```

| Servicio | Comprobación |
|---|---|
| Reservas | `http://localhost:8081/actuator/health` |
| Tickets | `http://localhost:8080/actuator/health` |

Ambos deben responder `{"status":"UP"}`. ms-mensajeria necesita RabbitMQ y Oracle, por eso se prueba en EC2. El resto de endpoints responde `401` hasta enviar un token de Azure AD. Los datos locales se conservan en `.local/`, excluido de Git.

### 4. Probar las API

En Postman importa [la colección](postman/Reservas-Tickets.postman_collection.json) y [el entorno Local](postman/Local.postman_environment.json). Completa `tenantId`, `clientId` y `clientSecret` en el entorno (el secreto no se sube a Git), selecciona el entorno y ejecuta las solicitudes en orden: `S3` obtiene el token y el resto lo hereda. Para AWS importa [el entorno AWS](postman/AWS.postman_environment.json): `reservasUrl` y `ticketsUrl` llevan la URL de invocación del API Gateway; `ec2ReservasUrl` y `ec2TicketsUrl`, la IP elástica (solo para salud y la prueba de acceso directo). Con los servicios locales encendidos también puedes ejecutar:

```bash
ACCESS_TOKEN=<jwt S3> ACCESS_TOKEN_DESCARGA=<jwt S6> python3 scripts/smoke.py
```

## Endpoints

### Reservas — puerto 8081

| Método | Ruta | Función |
|---|---|---|
| POST | `/api/eventos` | Crear evento |
| GET | `/api/eventos/{id}` | Consultar evento |
| POST | `/api/reservas` | Crear reserva |
| GET | `/api/reservas/{id}` | Consultar reserva |
| PATCH | `/api/reservas/{id}/estado` | Pagar o cancelar |
| GET | `/api/eventos/{id}/estadisticas` | Reservas, ventas e ingresos |

### Tickets — puerto 8080

| Método | Ruta | Función |
|---|---|---|
| POST | `/api/tickets` | Generar PDF en EFS y subir a S3 |
| GET | `/api/tickets/{id}` | Consultar metadatos |
| POST | `/api/tickets/{id}/s3` | Subir o reintentar |
| GET | `/api/tickets/{id}/archivo` | Descargar PDF desde S3 |
| GET | `/api/tickets/descarga?usuarioId=...` | ZIP del usuario |
| GET | `/api/tickets/descarga?eventoId=...` | ZIP del evento |
| PUT | `/api/tickets/{id}` | Modificar titular y asiento |
| DELETE | `/api/tickets/{id}` | Eliminar PDF de EFS y S3 |
| GET | `/api/tickets` | Historial paginado y filtrado |

Filtros: `eventoId`, `usuarioId`, `desde`, `hasta`, `estadoArchivo`, `page`, `size`. Fechas UTC: `desde` inclusivo y `hasta` exclusivo.

### Mensajería — puerto 8082

| Método | Ruta | Función |
|---|---|---|
| POST | `/api/mensajes/procesar?max=50` | Consumir la cola 1 y guardar en Oracle Cloud |
| GET | `/api/mensajes?ticketId=...` / `?eventoId=...` | Tickets guardados en `TICKETS_COLA` |
| GET | `/api/mensajes/colas` | Mensajes en la cola 1 y en la cola 2 |
| GET | `/api/mensajes/errores?max=20` | Ver la cola 2 sin consumirla |

## Estructura

```text
├── README.md
├── ms-reservas/                   # Eventos, reservas y estadísticas
├── ms-tickets/                    # PDF, EFS, S3, historial y productor RabbitMQ
├── ms-mensajeria/                 # Consumidor de la cola 1 → Oracle Cloud
├── ms-bff/                        # Backend for Frontend: compras, cola compras.pendientes, Oracle
├── frontend/                      # Tienda web (HTML/JS + MSAL + Azure AD B2C), nginx
├── db/oracle/                     # Scripts SQL de Oracle Autonomous Database
├── .github/workflows/ci-cd.yml     # Pruebas, imágenes y despliegue
├── deploy/                       # Preparación EC2, despliegue e IAM
├── postman/                      # Colección y entornos Local/AWS
└── scripts/                      # Arranque local y prueba REST
```

## Alcance

Proyecto académico: una EC2 y una réplica de cada servicio. Los puertos 8080–8082 quedan abiertos para el API Gateway, pero todo endpoint exige JWT; la consola de RabbitMQ (15672) se limita a la IP del integrante. La autenticación es de aplicación a aplicación (client credentials de Azure AD); no incluye pasarela de pagos y `PAGADA` registra un pago simulado.

El despliegue recrea contenedores con una interrupción breve. PostgreSQL conserva datos en un volumen Docker sobre EBS. Las imágenes se identifican con el SHA del commit.
