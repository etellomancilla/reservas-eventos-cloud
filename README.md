# Sistema de Reservas de Eventos y Tickets

Backend Spring Boot con generación de PDF, almacenamiento temporal en **EFS**, subida automática a **S3** y despliegue en **EC2 con GitHub Actions**. Todos los endpoints se publican en **AWS API Gateway** y exigen un **JWT de Azure AD (Microsoft Entra ID)**, validado tanto por el Gateway como por **Spring Security**.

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

Los servicios implementados son **ms-reservas** y **ms-tickets**.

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
| `AZURE_REQUIRED_ROLE` | Opcional. App role exigido (ej. `Tickets.Gestion`); vacío = basta token válido |

En EC2 se agregan a `/opt/reservas/app.env`; `deploy.sh` se detiene si faltan. En local se exportan antes de `scripts/run-local.sh`.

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

Todas usan el JWT Authorizer `azure-ad`. Cada integración HTTP reescribe la ruta con `overwrite:path = $request.path`.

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

Ambos deben responder `{"status":"UP"}`. El resto de endpoints responde `401` hasta enviar un token de Azure AD. Los datos locales se conservan en `.local/`, excluido de Git.

### 4. Probar las API

En Postman importa [la colección](postman/Reservas-Tickets.postman_collection.json) y [el entorno Local](postman/Local.postman_environment.json). Completa `tenantId`, `clientId` y `clientSecret` en el entorno (el secreto no se sube a Git), selecciona el entorno y ejecuta las solicitudes en orden: `S3` obtiene el token y el resto lo hereda. Para AWS importa [el entorno AWS](postman/AWS.postman_environment.json): `reservasUrl` y `ticketsUrl` llevan la URL de invocación del API Gateway; `ec2ReservasUrl` y `ec2TicketsUrl`, la IP elástica (solo para salud y la prueba de acceso directo). Con los servicios locales encendidos también puedes ejecutar:

```bash
ACCESS_TOKEN=<jwt> python3 scripts/smoke.py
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

## Estructura

```text
├── README.md
├── ms-reservas/                   # Eventos, reservas y estadísticas
├── ms-tickets/                    # PDF, EFS, S3 e historial
├── .github/workflows/ci-cd.yml     # Pruebas, imágenes y despliegue
├── deploy/                       # Preparación EC2, despliegue e IAM
├── postman/                      # Colección y entornos Local/AWS
└── scripts/                      # Arranque local y prueba REST
```

## Alcance

Proyecto académico: una EC2 y una réplica de cada servicio. Acceso HTTP limitado a las IP de los integrantes mediante el security group. La autenticación es de aplicación a aplicación (client credentials de Azure AD); no incluye pasarela de pagos y `PAGADA` registra un pago simulado.

El despliegue recrea contenedores con una interrupción breve. PostgreSQL conserva datos en un volumen Docker sobre EBS. Las imágenes se identifican con el SHA del commit.
