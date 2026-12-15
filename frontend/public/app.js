// Frontend de la tienda. Inicia sesión con Azure AD B2C (MSAL, código de autorización + PKCE)
// y llama al BFF (/api/bff/...) con el access token del usuario.
"use strict";

const cfg = window.TIENDA_CONFIG;
const b2cHost = `${cfg.tenantName}.b2clogin.com`;
const msalApp = new msal.PublicClientApplication({
  auth: {
    clientId: cfg.clientId,
    authority: `https://${b2cHost}/${cfg.tenantName}.onmicrosoft.com/${cfg.policy}`,
    knownAuthorities: [b2cHost],
    redirectUri: window.location.origin + "/",
    postLogoutRedirectUri: window.location.origin + "/",
  },
  cache: { cacheLocation: "sessionStorage" },
});
const loginScopes = ["openid", "offline_access", ...cfg.scopes];

const $ = (id) => document.getElementById(id);
const clp = new Intl.NumberFormat("es-CL", { style: "currency", currency: "CLP" });
const fecha = (iso) =>
  iso ? new Date(iso).toLocaleString("es-CL", { dateStyle: "medium", timeStyle: "short" }) : "—";

let cuenta = null;
let usuario = null;

// ---------- Sesión ----------

async function token() {
  try {
    const r = await msalApp.acquireTokenSilent({ scopes: cfg.scopes, account: cuenta });
    return r.accessToken;
  } catch (e) {
    if (e instanceof msal.InteractionRequiredAuthError) {
      await msalApp.acquireTokenRedirect({ scopes: cfg.scopes, account: cuenta });
    }
    throw e;
  }
}

async function api(ruta, opciones = {}) {
  const headers = { Authorization: `Bearer ${await token()}`, ...(opciones.headers || {}) };
  if (opciones.json !== undefined) {
    headers["Content-Type"] = "application/json";
    opciones.body = JSON.stringify(opciones.json);
  }
  const res = await fetch(`${cfg.apiBase || ""}/api/bff${ruta}`, { ...opciones, headers });
  if (!res.ok) {
    let mensaje = `Error ${res.status}`;
    try {
      const cuerpo = await res.json();
      mensaje = cuerpo.message || cuerpo.mensaje || mensaje;
    } catch (_) { /* respuesta sin JSON (por ejemplo, 401 de API Gateway) */ }
    if (res.status === 401) mensaje = "Tu sesión expiró o el token no es válido. Inicia sesión de nuevo.";
    throw new Error(mensaje);
  }
  return res;
}

function aviso(texto, tipo = "") {
  const p = $("aviso");
  p.textContent = texto;
  p.className = `aviso ${tipo}`;
  p.hidden = !texto;
}

function fila(celdas) {
  const tr = document.createElement("tr");
  for (const c of celdas) {
    const td = document.createElement("td");
    if (c instanceof Node) td.appendChild(c);
    else td.textContent = c;
    tr.appendChild(td);
  }
  return tr;
}

function boton(texto, accion, clase = "") {
  const b = document.createElement("button");
  b.textContent = texto;
  if (clase) b.className = clase;
  b.addEventListener("click", async () => {
    b.disabled = true;
    try { await accion(); } catch (e) { aviso(e.message, "error"); } finally { b.disabled = false; }
  });
  return b;
}

// ---------- Eventos ----------

async function cargarEventos() {
  const eventos = await (await api("/eventos")).json();
  const tbody = $("tabla-eventos");
  tbody.replaceChildren();
  if (eventos.length === 0) {
    tbody.appendChild(fila(["No hay eventos próximos", "", "", "", "", ""]));
    return;
  }
  for (const ev of eventos) {
    const cantidad = document.createElement("input");
    cantidad.type = "number";
    cantidad.min = "1";
    cantidad.max = String(Math.max(1, Math.min(10, ev.disponibles)));
    cantidad.value = "1";
    const comprar = boton("Comprar", () => comprarEntradas(ev, Number(cantidad.value)));
    if (ev.disponibles < 1) { comprar.disabled = true; cantidad.disabled = true; }
    tbody.appendChild(
      fila([ev.nombre, fecha(ev.fecha), clp.format(ev.precio), String(ev.disponibles), cantidad, comprar]));
  }
}

async function comprarEntradas(ev, cantidad) {
  if (!Number.isInteger(cantidad) || cantidad < 1 || cantidad > 10) {
    aviso("La cantidad debe estar entre 1 y 10 entradas.", "error");
    return;
  }
  const res = await api("/compras", { method: "POST", json: { eventoId: ev.id, cantidad } });
  mostrarResumen(await res.json());
  aviso(`Compra registrada: ${cantidad} entrada(s) para ${ev.nombre}.`, "ok");
  await Promise.all([cargarEventos(), cargarCompras()]);
}

function mostrarResumen(r) {
  const datos = [
    ["Evento", r.evento.nombre],
    ["Fecha del evento", fecha(r.evento.fecha)],
    ["Número de entradas", String(r.cantidad)],
    ["Precio unitario", clp.format(r.precioUnitario)],
    ["Total", clp.format(r.total)],
    ["Estado", r.estado],
    ["N° de compra", r.compraId],
  ];
  const dl = $("resumen-datos");
  dl.replaceChildren();
  for (const [k, v] of datos) {
    const dt = document.createElement("dt");
    dt.textContent = k;
    const dd = document.createElement("dd");
    dd.textContent = v;
    dl.append(dt, dd);
  }
  $("resumen").hidden = false;
  $("resumen").scrollIntoView({ behavior: "smooth" });
}

// ---------- Compras ----------

async function cargarCompras() {
  const todas = usuario?.roles.includes("ADMIN") && $("ver-todas").checked;
  const compras = await (await api(`/compras${todas ? "?todas=true" : ""}`)).json();
  const tbody = $("tabla-compras");
  tbody.replaceChildren();
  if (compras.length === 0) {
    tbody.appendChild(fila(["Aún no tienes compras", "", "", "", "", ""]));
    return;
  }
  for (const c of compras) {
    const estado = document.createElement("span");
    estado.className = `estado ${c.estado}`;
    estado.textContent = c.estado;
    if (c.motivo) estado.title = c.motivo;
    const accion =
      c.estado === "CONFIRMADA"
        ? boton("Descargar entradas", () => descargar(c), "secundario")
        : document.createTextNode(c.motivo || "");
    tbody.appendChild(fila([fecha(c.creadaEn), c.evento.nombre, String(c.cantidad), clp.format(c.total), estado, accion]));
  }
}

async function descargar(c) {
  const blob = await (await api(`/compras/${encodeURIComponent(c.compraId)}/entradas`)).blob();
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = `entradas-${c.compraId}.zip`;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 10000);
}

// ---------- Administración ----------

async function verColas() {
  const c = await (await api("/colas")).json();
  $("estado-colas").textContent = `${c.cola}: ${c.pendientes} pendiente(s) · ${c.errores}: ${c.conError} con error`;
}

async function procesarCola() {
  const r = await (await api("/compras/procesar", { method: "POST" })).json();
  $("resultado-cola").textContent =
    `Leídas: ${r.leidas}\nConfirmadas: ${r.confirmadas}\nRechazadas (a compras.errores): ${r.rechazadas}\n` +
    `Repetidas: ${r.duplicadas}\nPendientes en la cola: ${r.pendientes}`;
  await Promise.all([verColas(), cargarCompras(), cargarEventos()]);
}

async function agregarEvento(ev) {
  ev.preventDefault();
  const f = new FormData(ev.target);
  const body = {
    nombre: f.get("nombre").trim(),
    fecha: new Date(f.get("fecha")).toISOString(),
    precio: Number(f.get("precio")),
    capacidad: Number(f.get("capacidad")),
  };
  await api("/eventos", { method: "POST", json: body });
  ev.target.reset();
  aviso(`Evento "${body.nombre}" agregado.`, "ok");
  await cargarEventos();
}

// ---------- Inicio ----------

async function mostrarSesion() {
  const conectado = !!cuenta;
  $("btn-login").hidden = conectado;
  $("btn-logout").hidden = !conectado;
  $("bienvenida").hidden = conectado;
  $("eventos").hidden = !conectado;
  $("compras").hidden = !conectado;
  if (!conectado) return;

  usuario = await (await api("/me")).json();
  const admin = usuario.roles.includes("ADMIN");
  $("usuario").textContent = `${usuario.nombre}${admin ? " (ADMIN)" : ""}`;
  $("admin").hidden = !admin;
  $("ver-todas-label").hidden = !admin;
  await Promise.all([cargarEventos(), cargarCompras(), admin ? verColas() : null]);
}

async function iniciar() {
  await msalApp.initialize();
  const r = await msalApp.handleRedirectPromise();
  cuenta = r?.account || msalApp.getAllAccounts()[0] || null;
  if (cuenta) msalApp.setActiveAccount(cuenta);

  $("btn-login").addEventListener("click", () => msalApp.loginRedirect({ scopes: loginScopes }));
  $("btn-logout").addEventListener("click", () => msalApp.logoutRedirect({ account: cuenta }));
  $("btn-eventos").addEventListener("click", () => cargarEventos().catch((e) => aviso(e.message, "error")));
  $("btn-compras").addEventListener("click", () => cargarCompras().catch((e) => aviso(e.message, "error")));
  $("ver-todas").addEventListener("change", () => cargarCompras().catch((e) => aviso(e.message, "error")));
  $("btn-colas").addEventListener("click", () => verColas().catch((e) => aviso(e.message, "error")));
  const procesar = $("btn-procesar");
  procesar.addEventListener("click", async () => {
    procesar.disabled = true;
    try { await procesarCola(); } catch (e) { aviso(e.message, "error"); } finally { procesar.disabled = false; }
  });
  $("form-evento").addEventListener("submit", (e) => agregarEvento(e).catch((x) => aviso(x.message, "error")));

  await mostrarSesion();
}

iniciar().catch((e) => aviso(`No se pudo iniciar la sesión: ${e.message}`, "error"));
