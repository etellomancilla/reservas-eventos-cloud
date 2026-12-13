#!/usr/bin/env python3
"""Prueba REST contra servicios levantados. Crea un evento propio por ejecución."""
import hashlib
import io
import json
import os
import urllib.request
import urllib.error
import zipfile
from datetime import datetime, timedelta, timezone

RESERVAS = os.getenv("RESERVAS_URL", "http://localhost:8081")
TICKETS = os.getenv("TICKETS_URL", "http://localhost:8080")
MENSAJERIA = os.getenv("MENSAJERIA_URL", "http://localhost:8082")
# JWT de Azure AD copiados desde Postman: S3 (rol Tickets.Gestion) y S6 (rol Tickets.Descarga).
TOKEN = os.environ["ACCESS_TOKEN"]
TOKEN_DESCARGA = os.environ["ACCESS_TOKEN_DESCARGA"]

def request(base, method, path, body=None, expected=200, binary=False, token=None):
    req = urllib.request.Request(base + path, method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={"Content-Type": "application/json", "Authorization": "Bearer " + (token or TOKEN)})
    try:
        response = urllib.request.urlopen(req, timeout=45)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        raw = response.read()
        assert response.status == expected, (method, path, response.status, raw.decode(errors="replace"))
        return raw if binary else json.loads(raw) if raw else None

future = (datetime.now(timezone.utc) + timedelta(days=30)).isoformat()
event = request(RESERVAS, "POST", "/api/eventos", {"nombre": "Demo automática", "fecha": future, "capacidad": 10, "precio": 15000}, 201)
tickets = []
for user, state in [("usuarioX", "PAGADA"), ("usuarioX", "PAGADA"), ("usuarioY", "RESERVADA")]:
    reservation = request(RESERVAS, "POST", "/api/reservas", {"eventoId": event["id"], "usuarioId": user, "estado": state}, 201)
    ticket = request(TICKETS, "POST", "/api/tickets", {"reservaId": reservation["id"], "titular": "Ana Pérez", "asiento": f"A-{len(tickets)+1}"}, 201)
    tickets.append(ticket)
    assert ticket["estadoArchivo"] == "SINCRONIZADO"
    data = request(TICKETS, "GET", f'/api/tickets/{ticket["id"]}/archivo', binary=True, token=TOKEN_DESCARGA)
    assert data.startswith(b"%PDF-")
    assert hashlib.sha256(data).hexdigest() == ticket["sha256"]
first = tickets[0]
request(TICKETS, "POST", f'/api/tickets/{first["id"]}/s3')
updated = request(TICKETS, "PUT", f'/api/tickets/{first["id"]}', {"titular": "Ana González", "asiento": "B-10"})
assert updated["s3Key"] == first["s3Key"] and updated["sha256"] != first["sha256"]
for query, expected in [(f'eventoId={event["id"]}', 3), (f'eventoId={event["id"]}&usuarioId=usuarioX', 2)]:
    data = request(TICKETS, "GET", "/api/tickets/descarga?" + query, binary=True, token=TOKEN_DESCARGA)
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        assert len(archive.namelist()) == expected and archive.testzip() is None
history = request(TICKETS, "GET", f'/api/tickets?eventoId={event["id"]}&usuarioId=usuarioX')
assert history["totalElements"] == 2
stats = request(RESERVAS, "GET", f'/api/eventos/{event["id"]}/estadisticas')
assert (stats["reservasActivas"], stats["vendidas"], stats["pendientes"], stats["ingresos"]) == (3, 2, 1, 30000)
request(TICKETS, "DELETE", f'/api/tickets/{first["id"]}', expected=204)
request(TICKETS, "GET", f'/api/tickets/{first["id"]}/archivo', expected=404, token=TOKEN_DESCARGA)
deleted = request(TICKETS, "GET", f'/api/tickets?eventoId={event["id"]}&estadoArchivo=ELIMINADO')
assert deleted["totalElements"] == 1
# Roles: cada token solo sirve para sus endpoints.
request(TICKETS, "GET", f'/api/tickets/{tickets[1]["id"]}/archivo', expected=403)
request(TICKETS, "GET", "/api/tickets?size=1", expected=403, token=TOKEN_DESCARGA)
# Ticket fallido (duplicado) -> cola 2; la cola 1 se consume y queda en Oracle Cloud.
request(TICKETS, "POST", "/api/tickets", {"reservaId": tickets[1]["reservaId"], "titular": "Dup", "asiento": "Z"}, 409)
errores = request(MENSAJERIA, "GET", "/api/mensajes/errores?max=200")
assert any(m["mensaje"].get("reservaId") == tickets[1]["reservaId"] for m in errores["mensajes"])
procesado = request(MENSAJERIA, "POST", "/api/mensajes/procesar?max=200")
assert procesado["pendientesCola1"] == 0
ops = [r["operacion"] for r in request(MENSAJERIA, "GET", f'/api/mensajes?ticketId={first["id"]}')]
assert {"GENERAR", "SUBIR_S3", "MODIFICAR", "ELIMINAR"} <= set(ops), ops
print(json.dumps({"resultado": "OK", "colas": procesado, "eventoId": event["id"], "tickets": [t["id"] for t in tickets], "estadisticas": stats}, indent=2))
