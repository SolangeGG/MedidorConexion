require('dotenv').config();
const express = require('express');
const cors = require('cors');
const crypto = require('crypto');
const { pool } = require('./db');

const app = express();
app.set('trust proxy', true); // detrás del proxy de Render, req.ip trae la IP real del celular
app.disable('x-powered-by');
app.use(cors());
app.use(express.json({ limit: '100kb' }));

// ---------- Pruebas de red ----------

// Respuesta mínima: la app mide el tiempo de ida y vuelta
app.get('/ping', (req, res) => {
  res.set('Cache-Control', 'no-store');
  res.json({ ok: true });
});

// Bloque de bytes aleatorios reutilizado: no se comprime, así que el tráfico real es el medido
const BLOQUE = crypto.randomBytes(64 * 1024);

// Límites de las pruebas, para que un uso excesivo no sature al servidor ni agote su tráfico
const MAX_PRUEBAS = 30;                      // descargas y subidas a la vez (cada celular usa hasta 3)
const MAX_SEGUNDOS_DESCARGA = 15;            // la app pide 13
const MAX_BYTES_SUBIDA = 16 * 1024 * 1024;   // por pedido; la app envía bloques de hasta 4 MB
let pruebasActivas = 0;

function limitarPruebas(req, res, next) {
  if (pruebasActivas >= MAX_PRUEBAS) {
    return res.status(429).json({ error: 'Hay demasiadas pruebas en curso, probá de nuevo en un momento' });
  }
  pruebasActivas++;
  res.once('close', () => { pruebasActivas--; });
  next();
}

// Flujo de datos aleatorios durante ?segundos= (por defecto 12, máximo 15);
// la app corta la conexión cuando termina de medir
app.get('/descarga', limitarPruebas, (req, res) => {
  const segundos = Math.min(Math.max(Number(req.query.segundos) || 12, 1), MAX_SEGUNDOS_DESCARGA);
  const fin = Date.now() + segundos * 1000;
  res.set({ 'Content-Type': 'application/octet-stream', 'Cache-Control': 'no-store' });
  // HEAD pide solo los encabezados: como no se envían datos, el bucle de abajo nunca esperaría
  // al buffer y dejaría al servidor sin atender a nadie hasta terminar
  if (req.method === 'HEAD') return res.end();

  let cerrado = false;
  res.on('close', () => { cerrado = true; });

  const enviar = () => {
    while (!cerrado && Date.now() < fin) {
      if (!res.write(BLOQUE)) {          // buffer lleno: esperar a que se vacíe
        res.once('drain', enviar);
        return;
      }
    }
    if (!cerrado) res.end();
  };
  enviar();
});

const DESCARTE_INICIAL_SEG = 1; // arranque lento de TCP: no se cuenta el primer segundo

// Recibe y descarta los datos de la prueba de subida. La velocidad se mide acá, con los bytes
// que efectivamente llegaron (el celular solo sabe cuántos entregó a su conexión, no cuántos llegaron)
app.post('/subida', limitarPruebas, (req, res) => {
  const rechazar = () => {
    res.once('finish', () => req.destroy()); // se corta después de avisar
    res.status(413).set('Connection', 'close').json({ error: 'La subida supera el tamaño permitido' });
  };
  if (Number(req.headers['content-length']) > MAX_BYTES_SUBIDA) return rechazar();

  let bytes = 0;            // todo lo recibido
  let bytesMedidos = 0;     // lo recibido después del primer segundo
  let inicio = null;        // llegada del primer dato
  let inicioMedicion = null;

  req.on('data', (chunk) => {
    const ahora = process.hrtime.bigint();
    bytes += chunk.length;
    if (bytes > MAX_BYTES_SUBIDA) {          // envíos sin tamaño declarado
      if (!res.headersSent) rechazar();
      return;
    }
    if (inicio === null) inicio = ahora;
    if (inicioMedicion === null) {
      if (Number(ahora - inicio) / 1e9 >= DESCARTE_INICIAL_SEG) inicioMedicion = ahora;
    } else {
      bytesMedidos += chunk.length;
    }
  });
  req.on('end', () => {
    if (res.headersSent) return;
    const segundos = inicioMedicion === null ? 0 : Number(process.hrtime.bigint() - inicioMedicion) / 1e9;
    const mbps = segundos > 0 ? (bytesMedidos * 8) / (segundos * 1e6) : 0;
    res.json({ bytes_recibidos: bytes, bytes_medidos: bytesMedidos, segundos_medidos: segundos, mbps });
  });
  req.on('error', () => {
    if (!res.headersSent) res.status(400).json({ error: 'Subida interrumpida' });
  });
});

// ---------- Mediciones ----------

// Proveedor de Internet a partir de la IP pública (Android no lo informa en Wi-Fi)
async function proveedorPorIp(ip) {
  const limpia = (ip || '').replace('::ffff:', '');
  if (!limpia || limpia === '::1' || /^(127\.|10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(limpia)) return null;
  try {
    const r = await fetch(`http://ip-api.com/json/${limpia}?fields=status,isp`, {
      signal: AbortSignal.timeout(3000),
    });
    const d = await r.json();
    return d.status === 'success' ? d.isp : null;
  } catch {
    return null;
  }
}

const OBLIGATORIOS_NUM = ['descarga_mbps', 'subida_mbps', 'ping_ms', 'jitter_ms'];
const OPCIONALES_NUM = ['latitud', 'longitud', 'rssi_dbm', 'enlace_mbps', 'distancia_m', 'rsrp_dbm', 'snr_db'];
const OPCIONALES_TXT = ['ssid', 'banda', 'proveedor', 'operador', 'red_movil', 'dispositivo_id'];

// Valores posibles de cada número: [mínimo, máximo, ¿debe ser entero?]
const RANGOS = {
  descarga_mbps: [0, 100000], subida_mbps: [0, 100000], ping_ms: [0, 600000], jitter_ms: [0, 600000],
  latitud: [-90, 90], longitud: [-180, 180], distancia_m: [0, 99999],
  rssi_dbm: [-150, 0, true], enlace_mbps: [0, 100000, true],
  rsrp_dbm: [-160, 0, true], snr_db: [-300, 300, true],   // algunos celulares informan la señal/ruido x10
};
const MAX_TEXTO = 100;
const MAX_ID = 64;

// Fecha ISO 8601 (día, u opcionalmente día y hora) que además exista
const esFechaIso = (v) =>
  typeof v === 'string' && /^\d{4}-\d{2}-\d{2}([T ]\d{2}:\d{2}.*)?$/.test(v) && !Number.isNaN(Date.parse(v));

const esTexto = (v, maximo) => typeof v === 'string' && v.length <= maximo && !v.includes('\0');

function validar(b) {
  if (!b || typeof b !== 'object' || Array.isArray(b)) return ['El cuerpo debe ser un JSON'];
  const errores = [];
  for (const c of ['marca', 'modelo']) {
    if (!esTexto(b[c], MAX_TEXTO) || !b[c].trim()) errores.push(`${c} es obligatorio y debe ser un texto de hasta ${MAX_TEXTO} caracteres`);
  }
  if (!['WIFI', 'MOVIL'].includes(b.tipo_conexion)) errores.push('tipo_conexion debe ser WIFI o MOVIL');
  const anio = esFechaIso(b.fecha_hora) ? new Date(b.fecha_hora).getUTCFullYear() : null;
  if (anio === null || anio < 2020 || Date.parse(b.fecha_hora) > Date.now() + 2 * 86400000) {
    errores.push('fecha_hora debe ser una fecha real en formato ISO 8601');
  }
  for (const c of [...OBLIGATORIOS_NUM, ...OPCIONALES_NUM]) {
    const v = b[c];
    if (v == null && OPCIONALES_NUM.includes(c)) continue;
    const [minimo, maximo, entero] = RANGOS[c];
    if (typeof v !== 'number' || !Number.isFinite(v) || v < minimo || v > maximo || (entero && !Number.isInteger(v))) {
      errores.push(`${c} debe ser un número ${entero ? 'entero ' : ''}entre ${minimo} y ${maximo}`);
    }
  }
  for (const c of OPCIONALES_TXT) {
    const maximo = c === 'dispositivo_id' ? MAX_ID : MAX_TEXTO;
    if (b[c] != null && !esTexto(b[c], maximo)) errores.push(`${c} debe ser un texto de hasta ${maximo} caracteres`);
  }
  return errores;
}

app.post('/mediciones', async (req, res) => {
  const b = req.body;
  if (b && b.enlace_mbps === -1) b.enlace_mbps = null; // Android usa -1 cuando no conoce el dato
  const errores = validar(b);
  if (errores.length) return res.status(400).json({ errores });

  const esWifi = b.tipo_conexion === 'WIFI';
  const datos = {
    fecha_hora: new Date(b.fecha_hora).toISOString(),
    marca: b.marca, modelo: b.modelo, tipo_conexion: b.tipo_conexion,
  };
  for (const c of [...OBLIGATORIOS_NUM, ...OPCIONALES_NUM, ...OPCIONALES_TXT]) datos[c] = b[c] ?? null;

  // Los campos que no corresponden al tipo de conexión quedan vacíos
  const soloWifi = ['ssid', 'banda', 'proveedor', 'rssi_dbm', 'enlace_mbps', 'distancia_m'];
  const soloMovil = ['operador', 'red_movil', 'rsrp_dbm', 'snr_db'];
  for (const c of esWifi ? soloMovil : soloWifi) datos[c] = null;

  if (esWifi && !datos.proveedor) datos.proveedor = await proveedorPorIp(req.ip);

  const columnas = Object.keys(datos);
  try {
    const { rows } = await pool.query(
      `INSERT INTO mediciones (${columnas.join(', ')})
       VALUES (${columnas.map((_, i) => `$${i + 1}`).join(', ')}) RETURNING *`,
      columnas.map((c) => datos[c])
    );
    res.status(201).json(rows[0]);
  } catch (e) {
    console.error(e);
    res.status(500).json({ error: 'No se pudo guardar la medición' });
  }
});

// Historial, con filtros por tipo de conexión, banda, operador y fecha.
// Cada celular pide las suyas con dispositivo_id. La lista completa tiene la ubicación y la red de
// todos, por eso solo se entrega con la clave del grupo (variable de entorno CLAVE_ADMIN)
app.get('/mediciones', async (req, res) => {
  const { tipo_conexion, banda, operador, dispositivo_id, desde, hasta, clave } = req.query;
  const conClave = Boolean(process.env.CLAVE_ADMIN) && clave === process.env.CLAVE_ADMIN;
  if (!conClave && (typeof dispositivo_id !== 'string' || !dispositivo_id)) {
    return res.status(403).json({ error: 'Falta dispositivo_id (la lista completa requiere la clave del grupo)' });
  }
  // Cada filtro se acepta una sola vez y como texto
  for (const c of ['tipo_conexion', 'banda', 'operador', 'dispositivo_id', 'desde', 'hasta']) {
    if (req.query[c] !== undefined && !esTexto(req.query[c], MAX_TEXTO)) return res.status(400).json({ error: `${c} inválido` });
  }
  const condiciones = [];
  const valores = [];
  const agregar = (sql, valor) => { valores.push(valor); condiciones.push(sql.replace('?', `$${valores.length}`)); };

  if (tipo_conexion) agregar('tipo_conexion = ?', tipo_conexion.toUpperCase());
  if (banda) agregar('banda = ?', banda);
  if (operador) agregar('operador ILIKE ?', `%${operador}%`);
  if (dispositivo_id) agregar('dispositivo_id = ?', dispositivo_id);
  if (desde) {
    if (!esFechaIso(desde)) return res.status(400).json({ error: 'desde inválida' });
    agregar('fecha_hora >= ?', desde);
  }
  if (hasta) {
    if (!esFechaIso(hasta)) return res.status(400).json({ error: 'hasta inválida' });
    agregar('fecha_hora <= ?', hasta);
  }
  const limite = Math.min(Math.max(parseInt(req.query.limite, 10) || 100, 1), 1000);

  try {
    const { rows } = await pool.query(
      `SELECT * FROM mediciones ${condiciones.length ? 'WHERE ' + condiciones.join(' AND ') : ''}
       ORDER BY fecha_hora DESC LIMIT ${limite}`,
      valores
    );
    res.json(rows);
  } catch (e) {
    console.error(e);
    res.status(500).json({ error: 'No se pudo leer el historial' });
  }
});

app.get('/', (req, res) => res.json({ servicio: 'Medidor de Conexión - API', rutas: ['/ping', '/descarga', '/subida', '/mediciones'] }));

// Errores que no atrapó ninguna ruta (por ejemplo, un JSON mal formado): se responde sin detalles internos
app.use((err, req, res, next) => {
  if (res.headersSent) return next(err);
  const estado = err.status || 500;
  if (estado >= 500) console.error(err);
  res.status(estado).json({ error: estado >= 500 ? 'Error del servidor' : 'Pedido inválido' });
});

const PUERTO = process.env.PORT || 3000;
app.listen(PUERTO, () => console.log(`Servidor escuchando en el puerto ${PUERTO}`));
