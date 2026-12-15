# Minim

**Un reproductor de YouTube Music para Windows que apenas gasta RAM.**
**Y ahora también para el móvil: [📱 versión de Android](#-versión-para-móvil-android).**

Minim reproduce tu música de YouTube Music (tus playlists, tu biblioteca, tu historial, radios…)
ocupando **unos 40–55 MB de memoria**, en lugar de los cientos de MB que se come Spotify o una
pestaña de YouTube en el navegador. Está pensado para dejarlo abierto mientras juegas o trabajas
sin que te robe recursos.

> Nació para sonar al lado del simulador (DCS) sin quitarle ni CPU ni RAM, pero sirve igual para
> cualquiera que quiera un reproductor ligero de fondo.

---

## ⬇️ Descarga (esto es lo que quieres bajar)

👉 **Ve a la pestaña [Releases](../../releases) y baja `Minim-portable.zip`.**

Eso es **la versión lista para usar**:

1. Descomprime el ZIP donde quieras (por ejemplo en tu carpeta de usuario o en el Escritorio).
2. Abre la carpeta `Minim` y haz doble clic en **`Minim.exe`**.
3. Inicia sesión en tu cuenta de Google la primera vez (ver abajo) y a sonar.

No hay que instalar nada, ni Python, ni compilar nada. El ZIP ya trae dentro todo lo necesario
(el motor de audio, Python y yt-dlp, y el runtime de JavaScript). Solo Windows 10/11 de 64 bits.

> El resto del repositorio es el **código fuente**, para quien quiera mirarlo o compilarlo él mismo.
> Si solo quieres escuchar música, **no necesitas el código: te basta con el ZIP de Releases.**

---

## 📱 Versión para móvil (Android)

Minim también tiene **versión de teléfono**: una app nativa de Android con el mismo aspecto y la
misma idea (ligera: unos 90 MB mientras suena; sin anuncios de la app; tu propia cuenta de YouTube Music).

👉 **En [Releases](../../releases) baja `Minim-android-x.y.z.apk`** (es la versión para el móvil;
el ZIP es la de Windows). Ábrelo en el teléfono y acepta instalar desde esa fuente. Android 8 o
superior.

Qué trae la versión de móvil:

- Inicio, búsqueda y tu biblioteca (playlists, álbumes, artistas, "Me gusta").
- Cola, aleatorio, repetir, radio de una canción o de un artista, y **reproducción automática**
  de canciones parecidas cuando se acaba la cola.
- Sigue sonando con la pantalla apagada, con **controles en la pantalla de bloqueo y en la
  notificación** (y en los auriculares / el reloj).
- **Descargas para escuchar sin internet**: "Download" en el menú de una canción, playlist o
  álbum (o el botón ⬇ de su página). Las canciones descargadas están en Biblioteca → Downloads,
  que funciona sin conexión y sin iniciar sesión, y suenan desde el móvil aunque estés en línea.
- **Inicio de sesión con la cuenta de Google que ya tienes en el teléfono** ("Choose account",
  eliges la cuenta y das permiso a YouTube; sin escribir la contraseña). También se puede entrar
  con correo y contraseña, y elegir canal (también canales de marca).
- Igual que en el PC, **cuenta en tu historial de YouTube Music** lo que escuchas (y el tiempo
  escuchado), así tus recomendaciones siguen aprendiendo.

En el móvil no hace falta ni yt-dlp ni Node: los enlaces de audio se piden directamente a YouTube
con el cliente de visionOS, que los da sin cifrar. El código está en [`android/`](android) (Kotlin +
Jetpack Compose, audio con Media3/ExoPlayer).

**Compilarla tú:** con el SDK de Android instalado,
```
cd android
gradlew assembleRelease
```
El APK sale en `android/app/build/outputs/apk/release/`.

Ojo: el inicio con la cuenta del teléfono solo funciona en el APK de Releases, porque Google lo
autoriza por la firma del APK. Si la compilas tú (con otra firma), usa "Sign in with a password
instead".

---

## Primer uso: iniciar sesión

Minim usa tu propia sesión de YouTube Music, así que la primera vez hay que entrar con tu cuenta
de Google. Tienes dos formas:

- **Con Brave** (si lo tienes instalado): pulsa *Iniciar sesión*, se abre una ventana de Brave
  aparte (nunca tu Brave normal), entras en Google, esperas a que cargue YouTube Music y cierras
  esa ventana. Minim se queda con la sesión y borra las cookies del navegador.
- **Pegando la cookie**: si prefieres, puedes pegar las cabeceras/cookie de una sesión ya iniciada
  de `music.youtube.com` (copiadas desde las DevTools del navegador).

La sesión se guarda solo en tu equipo, en `%LOCALAPPDATA%\Minim`.

> Recomendado tener **YouTube Premium** para evitar anuncios; Minim reproduce lo que tu cuenta
> pueda reproducir.

---

## ¿Por qué gasta tan poca RAM?

| Reproductor | RAM típica en reposo |
|---|---|
| Pestaña de YouTube Music en el navegador | 400 MB – 1 GB+ |
| Spotify (app de escritorio) | 300–600 MB |
| **Minim** | **~40–55 MB** |

El truco es no cargar un navegador entero:

- La **interfaz** es [Slint](https://slint.dev/) dibujada por software (sin Chromium, sin WebView).
- El **audio** lo pone [libmpv](https://mpv.io/) cargado en el momento, **solo audio** (sin vídeo).
- Los **enlaces de streaming** los resuelve [yt-dlp](https://github.com/yt-dlp/yt-dlp) en un
  proceso aparte que **solo vive mientras hace falta**: busca el enlace de la siguiente canción y a
  los pocos minutos se cierra solo, así que sus ~70 MB no se quedan ocupados.
- Minim se pone a **prioridad por debajo de lo normal** a propósito: si estás jugando, el juego va
  primero.

---

## Cómo funciona por dentro

```
Minim.exe  ─┬─  interfaz Slint (renderizada por CPU)
            ├─  libmpv-2.dll          → motor de audio (se carga en caliente)
            ├─  cliente InnerTube      → tu música, playlists, búsqueda…
            └─  helper de Python  ────→ yt-dlp  (resuelve enlaces; se cierra al estar ocioso)
                   └─ (necesita un runtime de JavaScript: Node)
```

La sesión, los ajustes y la caché viven en `%LOCALAPPDATA%\Minim`.

---

## Compilar desde el código (para desarrolladores)

Si quieres compilarlo tú:

**Necesitas:**
- [Rust](https://rustup.rs/) (edición 2024).
- `libmpv-2.dll` (de los *mpv dev builds* de Windows) en `bin/libmpv-2.dll`, junto con
  `bin/libmpv.dll.a`.
- Un Python (3.13) con las dependencias del helper, en un venv en `venv/`:
  ```
  python -m venv venv
  venv\Scripts\pip install yt-dlp ytmusicapi websockets
  ```
- [Node.js](https://nodejs.org/) en el PATH (yt-dlp lo necesita para resolver enlaces de YouTube).
- (Opcional) Brave, para el inicio de sesión cómodo.

**Compilar:**
```
cd rs
cargo build --release
```
El ejecutable sale en `rs/target/release/minim.exe`. En ejecución busca `minim_helper.py` subiendo
desde su carpeta, y el Python en `venv\Scripts\python.exe`.

El icono y el acceso directo del Escritorio se generan con `make_icon.py`.

---

## Créditos y software de terceros

Minim no sería posible sin:

- **[mpv / libmpv](https://mpv.io/)** — motor de reproducción (licencia GPL/LGPL; se usa como
  biblioteca cargada en tiempo de ejecución, sin modificar).
- **[yt-dlp](https://github.com/yt-dlp/yt-dlp)** — resolución de enlaces.
- **[Slint](https://slint.dev/)** — interfaz de usuario.
- **[ytmusicapi](https://github.com/sigma67/ytmusicapi)** — ayuda con la autenticación.
- **[Node.js](https://nodejs.org/)** — runtime de JavaScript que necesita yt-dlp.

Cada uno conserva su propia licencia; en el ZIP portable se incluyen esos componentes para que
funcione sin instalar nada.

La versión de Android usa además **[AndroidX Media3 / ExoPlayer](https://developer.android.com/media/media3)**,
**[Jetpack Compose](https://developer.android.com/compose)**, **[OkHttp](https://square.github.io/okhttp/)**
y **[Coil](https://coil-kt.github.io/coil/)** (todos Apache 2.0).

## Aviso

Proyecto **personal**, sin ánimo de lucro y **sin relación con Google, YouTube ni Spotify**. Es un
cliente para tu propia cuenta; respeta los términos del servicio y, para quitar anuncios, usa una
suscripción de YouTube Premium. Las marcas citadas pertenecen a sus dueños.

## Licencia

El código de Minim se publica bajo licencia **MIT** (ver [LICENSE](LICENSE)).
