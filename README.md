# MemeControl Remoto

Ve y controla la pantalla de tu laptop **Ubuntu** desde tu **Android**, por tu
WiFi local. Ligero de RAM en el celular y en la laptop, sin nube, sin cuentas,
sin internet. **Completamente gratis** (licencia MIT).

![App: conectar](capturas/01-app-conectar.png)
![App: control con barras en los costados](capturas/02-app-control.png)

## Instalación

### 1. En la laptop (Ubuntu), una sola vez

Descarga `MemeControl-Ubuntu.sh` y corre:

```bash
bash MemeControl-Ubuntu.sh
```

El instalador:

- Instala lo que falte (ffmpeg, xdotool/ydotool, capturadores).
- Deja icono **MemeControl** en Aplicaciones y en el Escritorio.
- Crea el servicio automático `memecontrol` (systemd de usuario): arranca
  solo al prender la laptop, se reinicia solo si se cae y corre en segundo
  plano — **puedes cerrar la terminal** y sigue abierto.
- Abre el firewall local automáticamente, para que funcione a la primera:

```bash
sudo ufw allow 8765/tcp
sudo ufw allow 8766/udp
```

(Si algo no conecta, corre esos dos códigos a mano.)

![Terminal: instalador](capturas/03-terminal-instalador.png)

### 2. Tu PIN, desde el teléfono (sin tocar código ni terminal)

Cada quien pone la contraseña que quiera:

- **Primer uso:** abre la app, escribe el PIN que quieras crear
  (4 a 12 dígitos) y toca **Conectar**. Queda creado en tu laptop.
  Hazlo en tu WiFi de casa apenas instales.
- **Cambiarlo:** botón **Cambiar PIN** en la app; pide el PIN actual.
- El PIN se guarda solo en tu laptop, como **hash** en
  `~/.config/memecontrol/pin.hash` (permisos 600). Nunca en claro,
  nunca en este repositorio. Si ya tenías PIN y actualizas, se conserva.
- Opcional, si prefieres fijarlo al instalar:
  `bash MemeControl-Ubuntu.sh --pin=TU-PIN`

### 3. En el celular

1. Instala la APK de MemeControl (pestaña **Releases** de este repo, o
   compílala con `android/build.sh`).
2. Mismo WiFi que la laptop.
3. Toca **Buscar mi laptop en la red** o escribe su IP (puerto 8765).
4. Escribe tu PIN y toca **Conectar**.

La app recuerda IP, puerto y calidad. El PIN **no** se guarda en el celular:
se pide al abrir la app.

## Control

- Toque = click. Arrastrar = arrastrar. Presión larga = click derecho.
- Dos dedos = zoom. Modo **Mover vista** para mover la imagen ampliada.
- Controles repartidos en los dos costados: teclado, click derecho, rueda,
  calidad, Esc, Tab, Enter, Ctrl+C/V, Alt+Tab, Super, flechas, salir.
- **Teclado automático:** al tocar un campo de texto en la laptop, el teclado
  del celular se abre solo (cursor I-beam en X11 y/o foco AT-SPI). Si tu
  sesión no lo permite detectar, queda el botón **Teclado** manual.
- Si la pantalla está suspendida al conectar, se enciende sola y puedes
  teclear tu contraseña de entrada desde el celular.
- Calidad Baja 640px / Media 960px / Alta 1280px, para cuidar RAM y datos.

## Servidor

Python, solo biblioteca estándar (`servidor/memecontrol.py`), video MJPEG.
En X11 captura continua con ffmpeg x11grab (lo más fluido); en Wayland captura
por fotos (máx. 6 fps) y control con ydotool.

![Terminal: estado del servidor](capturas/04-servidor-estado.png)

Comandos del servicio en la laptop:

```bash
systemctl --user status memecontrol    # ver estado
systemctl --user stop memecontrol      # detener
systemctl --user start memecontrol     # arrancar
systemctl --user restart memecontrol   # reiniciar
journalctl --user -u memecontrol -f    # registros
systemctl --user disable --now memecontrol   # quitar arranque automático
```

## Seguridad

- Es HTTP en tu **red local** con tu PIN propio. **No abras el puerto 8765
  a internet** ni en el módem.
- 8 PIN incorrectos bloquean esa IP por 1 minuto.
- Crea tu PIN en el primer uso apenas instales, en tu WiFi de casa: mientras
  no haya PIN, el primero que conecte en tu red lo crea.
- Sin nube, sin cuentas, sin telemetría. Todo queda en tu casa.

## Código

- `MemeControl-Ubuntu.sh` — instalador + lanzador + servicio, un solo archivo
  (trae el servidor embebido).
- `servidor/memecontrol.py` — servidor Python (solo biblioteca estándar).
- `android/` — app Android nativa sin librerías; `android/build.sh` compila
  sin Gradle (aapt2 + javac + d8 + zipalign + apksigner; ajusta la firma a tu
  propia llave).
- `LEEME.txt` — guía completa en español.

## Licencia

MIT — úsalo, cópialo y modifícalo gratis. Ver [LICENSE](LICENSE).
