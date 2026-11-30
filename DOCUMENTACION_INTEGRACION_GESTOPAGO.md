# Documentación Técnica de Integración y Arquitectura — Ecosistema Digital Fintech GestoPago

**Asignatura:** Desarrollo de Aplicaciones Móviles / Aplicaciones Web Progresivas  
**Unidad II:** Desarrollo de un ecosistema de comercio digital mediante integración de servicios REST  
**Versión:** 3.0 (Ecosistema Web + Móvil, 2FA TOTP/PIN, Sesión Única Redis y Despliegue HTTPS en Render)  
**Fecha:** Noviembre 2026  

---

## 1. Descripción General y Arquitectura del Ecosistema

El ecosistema comercial permite a un mismo usuario operar indistintamente desde una **Aplicación Web (Static Site HTTPS en Render)** y una **Aplicación Móvil (Flutter / Android APK)** compartiendo credenciales, saldo, catálogo de productos, compras e historial en tiempo real, sin duplicar la lógica de negocio del backend.

```mermaid
flowchart LR
    Web["App Web (Flutter Web / HTTPS Render)"] --> API["Backend REST (Spring Boot 3 / Java 21)"]
    Mobile["App Móvil (Flutter Android APK)"] --> API
    API --> PG["PostgreSQL (Clientes, Cuentas, 904 Productos, Transacciones, Catálogos)"]
    API --> Redis["Redis (Sesión Única con TTL 5 min + Caché de Catálogo)"]
    API --> GP["GestoPago API (Auth JWT, getProductList, verifyReference, sendTx, confirmTx)"]
    Web -. "PNG público por idServicio (&lt;img&gt;)" .-> GPImg["GestoPago Static Images"]
    Mobile -. "PNG público por idServicio (Image.network)" .-> GPImg
```

### Principios de Diseño Implementados
1. **Infraestructura única compartida:** ambas plataformas consumen exactamente los mismos endpoints `/api/v1/**`.
2. **Integridad financiera atómica:** reserva de saldo (*hold balance*), idempotencia estricta (`Idempotency-Key`), liquidación en éxito (`SUCCEEDED`) y liberación inmediata en rechazo (`FAILED`).
3. **Autenticación en doble capa:** sesión corta por JWT (5 min) + segundo factor validado en servidor (**Google Authenticator TOTP de 6 dígitos** o **PIN criptográfico BCrypt de 4 dígitos**).
4. **Control centralizado de sesión única:** Redis almacena la sesión vigente por usuario con TTL automático; si el usuario inicia sesión en otro dispositivo, el sistema detecta la sesión activa, solicita confirmación y revoca la sesión anterior.
5. **Protección de información y defensa en profundidad:** comunicación HTTPS, `AntiInjectionFilter` contra SQLi/XSS, parser XML protegido contra XXE, cabeceras de seguridad CSP/X-Frame-Options/No-Referrer, tokens solo en memoria en el cliente (expiran al cerrar la app o pestaña) y normalización de errores sin filtrar información interna.

---

## 2. Flujo de Autenticación, 2FA y Sesión Única

```mermaid
sequenceDiagram
    autonumber
    actor User as Usuario (Web o Móvil)
    participant API as Backend Spring Boot
    participant Redis as Redis (Sesiones TTL 5m)
    participant DB as PostgreSQL

    User->>API: POST /api/v1/auth/pre-login (correo, password, forceClosePrevious, platform)
    API->>DB: Validar credenciales (BCrypt) y estado activo
    API->>Redis: Consultar llave user_session:{correo} y validar vigencia JWT
    alt Sesión activa vigente en otro dispositivo y forceClosePrevious=false
        API-->>User: HTTP 200 { activeSessionDetected: true }
        Note over User: Se muestra alerta solicitando cerrar la sesión anterior
        User->>API: POST /api/v1/auth/pre-login (forceClosePrevious: true)
    end
    API-->>User: HTTP 200 { requires2fa: true, activeSessionDetected: false }
    User->>API: POST /api/v1/auth/verify-2fa (correo, password, codigo2fa)
    API->>DB: Verificar TOTP (Google Authenticator) o PIN (BCrypt) en servidor
    API->>Redis: Eliminar sesión previa y guardar nueva sesión con TTL = 5 min
    API-->>User: HTTP 200 { accessToken, refreshToken, numeroCuenta, nombreCompleto }
```

### Gestión de Inactividad y Expiración
- **Renovación silenciosa mientras hay actividad:** si el usuario interactúa (clics, movimiento, scroll o teclado), el cliente invoca `POST /api/v1/auth/refresh` cada 3 minutos para renovar el `accessToken` y extender el TTL en Redis.
- **Expiración por inactividad real:** tras **5 minutos** sin actividad, el cliente ejecuta `POST /api/v1/auth/logout`, elimina la sesión en Redis y limpia `refresh_token` en PostgreSQL antes de redirigir al Login.
- **Cierre de app / pestaña:** en Web se dispara un `fetch(..., { keepalive: true })` en `pagehide`/`beforeunload` y en móvil en `AppLifecycleState.detached`; además los tokens viven únicamente en memoria RAM (no en `localStorage` ni `SharedPreferences`).

---

## 3. Flujo Transaccional de Compras con GestoPago

### 3.1 Cobertura del Catálogo (904 Productos)
Se soportan las 6 modalidades (`tipoFront`) presentes en el catálogo oficial de GestoPago almacenado en PostgreSQL y cacheado en Redis:
- **`tipoFront = 1`:** Productos de precio fijo (recargas telefónicas, paquetes de datos, pines digitales `idCatTipoServicio` `10`/`11`, aportaciones AFORE, Pase, EasyTrip). Se valida coincidencia exacta de precio (`monto == precio`).
- **`tipoFront = 2`:** Pago de servicios y recibos con monto variable (agua, luz, gas, pospago, telecomunicaciones, prepago con montos variables).
- **`tipoFront = 4`:** Consulta y pago con verificación previa de referencia (`verifyReference.do`) antes del despacho a `sendTx.do`.
- **`tipoFront = 5`, `30`, `40`:** Servicios por catálogo (Netwey, Oriflame) y envíos de dinero bancarios (BBVA, Banamex, Banorte, Santander, Mercado Pago, Nu, etc.).

### 3.2 Estados Oficiales y Manejo de Errores de GestoPago
El sistema distingue explícitamente los 4 escenarios requeridos:
1. **Compra Exitosa (`SUCCEEDED`, código `01`):** captura definitiva del saldo retenido, guarda `providerTransactionId`, `providerAuthorization`, `pin`/`legend` y genera comprobante visual.
2. **Compra Rechazada (`FAILED`, p. ej. código `05` IP no autorizada, `44`, `70`):** libera de inmediato el saldo retenido en PostgreSQL y muestra el código y motivo del error en pantalla completa.
   - *Sanitización de seguridad:* cuando GestoPago rechaza por IP no registrada (código `05`, código `55` con volcado interno `validationCompleted`/`validIPS`, HTTP `401`/`403` o falta de token por bloqueo en auth), el parser (`GestoPagoTxXmlParser`) y el gateway (`GestoPagoGatewayService`) normalizan la respuesta a **`providerCode: "05"`** con mensaje limpio, evitando exponer listas internas de IPs (`validIPS`) o credenciales de distribuidor.
3. **Compra Pendiente (`UNKNOWN` / `PROCESSING`, código `06` o timeout de red):** conserva retención temporal y delega al scheduler `reconcileUnknownTransactions` (`confirmTx.do`) para conciliar el resultado definitivo.
4. **Error de Comunicación (HTTP `503`/`504` / pérdida de red):** notifica de forma clara al usuario sin perder trazabilidad ni duplicar cargos gracias a `Idempotency-Key`.

### 3.3 Imágenes Representativas de Productos
Las imágenes se cargan directamente desde el patrón público de GestoPago usando el `idServicio` de cada producto:
`https://gestopago.portalventas.net/sistema/images/gestopago/servicios/{idServicio}.png`
- En **Móvil (Android/iOS)** se renderizan con `Image.network`.
- En **Web (Chrome/Edge)** se renderizan con etiqueta HTML `<img>` nativa vía `HtmlElementView` (`monograma_image_web.dart`) para evitar bloqueos CORS del motor CanvasKit.
- Si un servicio devuelve `404` o no cuenta con logotipo, el widget `Monograma` muestra automáticamente un monograma con las iniciales del servicio.

---

## 4. Especificación Completa de Endpoints REST

Todas las respuestas utilizan la envoltura estándar `GenericResponse<T>`:
```json
{
  "codigo": 0,
  "mensaje": "Descripción legible del resultado",
  "data": {}
}
```
- `codigo: 0` → Operación exitosa.
- `codigo: 1` → Error de validación de campos (`@Valid` / formato).
- `codigo: 2` → Error de negocio, seguridad o rechazo de proveedor.

> **Convención arquitectónica:** los endpoints transaccionales y de consulta privada no exponen identificadores sensibles en `@PathVariable`; todos los parámetros viajan en `@RequestBody` sobre HTTPS.

### 4.1 Autenticación y Sesiones

| Endpoint | Método | Auth | Request (JSON / Headers) | Response `data` | Códigos HTTP |
| :--- | :---: | :---: | :--- | :--- | :---: |
| `/api/v1/auth/pre-login` | `POST` | Pública | `{"correo", "password", "forceClosePrevious", "platform"}` | `{"activeSessionDetected", "requires2fa", "mensaje2fa", "correo"}` | `200`, `400`, `401`, `410` |
| `/api/v1/auth/verify-2fa` | `POST` | Pública | `{"correo", "password", "codigo2fa", "forceClosePrevious", "platform"}` | `{"accessToken", "refreshToken", "numeroCuenta", "clienteId", "nombreCompleto", "correo"}` | `200`, `400`, `401`, `410` |
| `/api/v1/auth/refresh` | `POST` | Pública (con `refreshToken`) | `{"correo", "refreshToken"}` | `{"accessToken", "refreshToken", "correo"}` | `200`, `401` |
| `/api/v1/auth/logout` | `POST` | Bearer JWT / Body | Header `Authorization: Bearer <JWT>`, Body `{"correo"}` | `{"mensaje": "Sesion cerrada exitosamente"}` | `200` |
| `/api/v1/clientes` | `POST` | Pública | Datos personales (`nombre`, `segundoNombre`, apellidos, `fechaNacimiento`, `curp`, `rfc`, `sexo`), contacto (`correo`, `telefonoMovil`, `password`, `ocupacion`, `empresa`, `ingresoMensual`) y `domicilio` | `{"numero_cuenta", "pin", "totp_secret", "totp_uri", "aviso_seguridad"}` | `201`, `400`, `409` |

### 4.2 Perfil y Seguridad de Cuenta

| Endpoint | Método | Auth | Request (JSON) | Response `data` | Códigos HTTP |
| :--- | :---: | :---: | :--- | :--- | :---: |
| `/api/v1/usuarios/perfil` | `POST` | Bearer JWT + `X-Session-Token` | — | Datos del cliente (`nombreCompleto` incluyendo `segundoNombre`, `correo`, `rfc`, `curp`, `telefonoMovil`) y lista `cuentas` (`numeroCuenta`, `saldo`, `saldoRetenido`, `saldoDisponible`) | `200`, `401` |
| `/api/v1/usuarios/verificar-pin` | `POST` | Bearer JWT + `X-Session-Token` | `{"pin": "1234"}` | `{"valido": true}` | `200`, `400`, `401` |
| `/api/v1/usuarios/pin` | `PATCH` | Bearer JWT + `X-Session-Token` | `{"pin": "5678"}` | `{"mensaje": "PIN de seguridad actualizado exitosamente."}` | `200`, `400`, `401` |
| `/api/v1/usuarios/password` | `PATCH` | Bearer JWT + `X-Session-Token` | `{"passwordActual", "passwordNueva", "passwordConfirmacion"}` | `{"mensaje": "Contrasena actualizada exitosamente."}` | `200`, `400`, `401` |

### 4.3 Catálogo, Compras e Historial GestoPago

| Endpoint | Método | Auth | Request (JSON / Headers) | Response `data` | Códigos HTTP |
| :--- | :---: | :---: | :--- | :--- | :---: |
| `/api/v1/gestopago/products` | `GET` | Pública | — | Lista de productos (`idProducto`, `idServicio`, `servicio`, `producto`, `tipoFront`, `idCatTipoServicio`, `precio`, `tipoReferencia`, `legend`) | `200`, `502`, `503` |
| `/api/v1/gestopago/products/sync` | `POST` | Pública / Admin | — | `{"mensaje", "total_productos"}` | `200`, `502`, `503` |
| `/api/v1/gestopago/transactions/pagar` | `POST` | Bearer JWT + `X-Session-Token` + `Idempotency-Key` | `{"idempotencyKey", "numeroCuenta", "idProducto", "idServicio", "monto", "telefono", "referencia", "pin"}` | `operationId`, `upc`, `estado` (`SUCCEEDED`, `FAILED`, `UNKNOWN`), `monto`, `providerCode`, `providerMessage`, `providerTransactionId`, `providerAuthorization`, `pin`, `legend`, `createdAt`, `completedAt` | `200`, `400`, `401`, `403`, `404`, `409`, `422` |
| `/api/v1/gestopago/transactions/historial` | `POST` | Bearer JWT + `X-Session-Token` | — | Lista de `PaymentTransactionResponse` del usuario autenticado (ordenadas de más reciente a más antigua) | `200`, `401` |
| `/api/v1/gestopago/transactions/detalle` | `POST` | Bearer JWT + `X-Session-Token` | `{"operationId": "<UUID>"}` | Objeto `PaymentTransactionResponse` completo de la operación | `200`, `401`, `403`, `404` |

### 4.4 Catálogos Relacionales de Registro

| Endpoint | Método | Parámetros Query | Descripción |
| :--- | :---: | :--- | :--- |
| `/api/v1/catalogos/paises` | `GET` | `q` (opcional) | Catálogo oficial de 30 países + opción `Otro`. |
| `/api/v1/catalogos/ocupaciones` | `GET` | `q` (opcional) | Catálogo de ocupaciones + opción `Otra`. |
| `/api/v1/catalogos/estados` | `GET` | `paisId`, `q` (opcional) | Estados/entidades federativas en cascada. |
| `/api/v1/catalogos/municipios` | `GET` | `estadoId`, `q` (opcional) | Municipios/alcaldías en cascada. |
| `/api/v1/catalogos/colonias` | `GET` | `municipioId`, `q` (opcional) | Colonias/comunidades con código postal SEPOMEX. |

### 4.5 Manejo de Códigos HTTP y Errores (`GlobalExceptionHandler`)
- **`400 Bad Request` (`codigo: 1`):** campos faltantes, formato inválido (CURP/RFC/teléfono/monto), monto alterado en `tipoFront = 1`, o intento de inyección detectado por `AntiInjectionFilter`.
- **`401 Unauthorized` (`codigo: 2`):** credenciales inválidas, 2FA/PIN incorrecto, token JWT expirado o sesión desplazada por inicio de sesión en otro dispositivo (`SESION_DESPLAZADA`).
- **`403 Forbidden` (`codigo: 2`):** intento de consultar una cuenta o transacción perteneciente a otro usuario.
- **`404 Not Found` (`codigo: 2`):** producto, cuenta u operación inexistente.
- **`409 Conflict` (`codigo: 2`):** saldo disponible insuficiente, correo/CURP/RFC duplicado o reutilización de `Idempotency-Key` con parámetros distintos.
- **`502` / `503` / `504`:** indisponibilidad o timeout con GestoPago (sin filtrar trazas ni detalles internos gracias a `server.error.include-stacktrace=never`).

---

## 5. Evidencia de Trazabilidad Real con GestoPago

Operación real ejecutada contra la pasarela GestoPago y persistida en `gestopago_transactions`:
- **ID Operación (`operationId`):** `bc077ae8-d959-4992-af7e-2499af4d4573`
- **Folio UPC:** `MVVQ2E2IP6STF`
- **Producto:** `406` (*Telcel — Recarga $100*)
- **Importe:** `$100.00 MXN` (Saldo cuenta `0144407057`: `$1,000.00` → `$900.00`)
- **Estado:** `SUCCEEDED` | **Código GestoPago:** `01` (*Operación realizada con éxito*)
- **Folio GestoPago:** `952052268` | **Autorización Carrier:** `100096887`

En entornos cuya IP pública no está registrada en la lista blanca del distribuidor de pruebas, el consumo real contra GestoPago se registra como `FAILED` con **`providerCode: "05"`**, liberando automáticamente el saldo retenido y mostrando el comprobante de rechazo al usuario.

---

## 6. Escenario Práctico de Demostración (Web + Móvil)

1. Abrir la **App Móvil (Android APK)** conectada vía HTTPS al backend en Render.
2. Iniciar sesión con usuario y contraseña y completar la verificación **2FA** (Google Authenticator o PIN).
3. Consultar el **Catálogo de Productos** (categorías, buscador, logos oficiales `Monograma` y pantalla de detalle).
4. Seleccionar un producto, confirmar la compra con PIN y visualizar el comprobante de resultado.
5. Consultar el **Historial de Compras** (filtrado por defecto a operaciones exitosas) y abrir el detalle en pantalla completa.
6. Abrir la **App Web (HTTPS en Render)** e intentar iniciar sesión con las mismas credenciales: comprobar la alerta de **Sesión Activa Detectada**.
7. Confirmar el cierre de la sesión anterior, completar 2FA en Web y verificar que la sesión móvil fue cerrada y que la Web muestra exactamente el mismo saldo, catálogo e historial.
