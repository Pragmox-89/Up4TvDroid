# Up4TvDroid — un capricho personal

> **Esto no es un producto comercial.** Es mi fork personal de [CleanYourTV](https://github.com/Gathin23/cleanyourtv), hecho para mejorar mi propia Android TV. Lo hice por el gusto de lograrlo: un capricho, un logro personal. No busco venderlo, dar soporte ni competir con el proyecto original.

## Qué es

Up4TvDroid es una adaptación personal de CleanYourTV: un launcher limpio para Android TV/Google TV, sin publicidad, que reemplaza la pantalla de inicio del fabricante. El proyecto base es de **Gathin23** y tiene licencia MIT; todo el crédito es suyo.

Este fork no cambia el propósito: lo uso en mi propia TV. La diferencia son las mejoras que hice encima, en tres frentes: launcher, addons y herramientas.

## Crédito

- Proyecto original: [Gathin23/cleanyourtv](https://github.com/Gathin23/cleanyourtv) — MIT.
- Fuente de este fork: [Pragmox-89/Up4TvDroid](https://github.com/Pragmox-89/Up4TvDroid).
- La tipografía Outfit del launcher conserva su licencia SIL OFL 1.1.

## Dónde están mis cambios

En la rama [`fix/launcher-defects-uninstall-and-stalls`](https://github.com/Pragmox-89/Up4TvDroid/compare/main...fix/launcher-defects-uninstall-and-stalls), no en `main`.

- **3 commits**
- **18 archivos**
- **+749 / −64 líneas**

`main` sigue el upstream de Gathin23. No mergeé la rama porque está **194 commits detrás** del upstream: hacerlo exigiría resolver conflictos y volver a probar todo en la TV. Es un proyecto personal; prefiero que las mejoras estén visibles y separadas antes que romper la base.

## Mis mejoras

### 1. Launcher: seis defectos, desinstalar y dos congelamientos menos

**Seis defectos corregidos:**

1. `InputKeyService` estaba declarado `exported="false"` con un intent-filter de servicio de accesibilidad: el sistema no podía vincularlo y la función estaba muerta. Ahora es `exported="true"` con `BIND_ACCESSIBILITY_SERVICE`, igual que `HomeKeyService`.
2. `GuardKeep` escribía `ACCESSIBILITY_ENABLED=1` sin mirar la lista: volvía a encender todos los demás servicios. Ahora solo toca el suyo.
3. El helper se reañadía a la lista sin respetar que el usuario lo apagara en Ajustes. Un `ContentObserver` registra esa decisión y la respeta; un force-stop sigue restaurándolo.
4. `AppLibraryDialog` tenía un `LOADER` estático que nunca se cerraba y `load()` capturaba el `PackageManager` de la Activity, reteniendo un Home recreado. Ahora el loader se recrea por apertura, usa el contexto de la aplicación y se apaga al cerrar.
5. `LauncherSettingsActivity.changed()` escribía la revisión con `apply()` y podía perderse o aterrizar dos veces. Ahora usa `commit()`.
6. `MainActivity.onDestroy()` llamaba `super.onDestroy()` primero. Ahora va al final, y además cancela las lecturas de Coocaa y cierra la biblioteca.

**Además:**

- **Fila “Uninstall”** en la biblioteca de apps: `ACTION_DELETE` + `REQUEST_DELETE_PACKAGES`; entrega el paquete al desinstalador del sistema y muestra un toast si el firmware lo rechaza.
- **Primer fondo de pantalla fuera del hilo principal**: `WallpaperPlayer` decodifica la primera imagen en el hilo de decodificación y la publica con `root.post`. En la TV se midió un frame de **1.325 ms** atascado en el hilo principal por decodificar el PNG.
- **Lista de entradas de Coocaa fuera del hilo principal**: `CoocaaSources` consulta el proveedor de otro proceso con watchdog de **2,5 s**, caché con TTL de **30 min** y etiquetas resueltas una sola vez por entrada.

**Evidencia:** `assembleDebug` + `testDebugUnitTest`, **45 suites / 332 tests / 0 fallos**; APK instalado en la TV con md5 verificado; `REQUEST_DELETE_PACKAGES` como `granted=true`; launcher reanudado con el buffer de crashes vacío.

### 2. Addons: secretos cifrados y hostname verificado

- **Frigate Glance**: el verificador aceptaba cualquier hostname (`(host, session) -> true`) y fijaba el primer certificado que respondiera. Ahora exige que el certificado nombre el host configurado, falla cerrado si no hay host y deja la IP de LAN al pin como antes.
- **Ad-blocking y Smart Home**: la contraseña de Pi-hole/AdGuard y el token de Home Assistant vivían en `SharedPreferences` en claro. Ahora se guardan con **AES-GCM** y una clave del **AndroidKeyStore**, con alias por addon, migración en sitio y fallback si el Keystore de la TV no sirve.
- **`network.xml`**: el cleartext app-wide queda documentado; cada addon solo habla con la dirección configurada por el usuario.

**Evidencia:** 151 tests de frigate-glance, 17 de ad-blocking y 38 de smart-home, todos verdes; harness JVM con certificados reales de `keytool` y `SharedPreferences` falso para la migración.

### 3. Herramientas: timeouts y estado multi-usuario

- **`manage.py`**: `tv()` espera **120 s** y `run()` **300 s**. Un socket ADB colgado ya no bloquea la ejecución hasta Ctrl-C ni deja el APK a medio empujar; el timeout explica qué quedó sin terminar y sale con código 2.
- **`theme_restart.py`**: espera **120 s** como el resto del repo, no 15 s; una TV fría ya no reporta un fallo falso.
- **`bench.py`**: `close()` avisa por stderr si falla, en vez de tragarse el error y devolver un dump vacío como si fueran datos.
- **`manage.py status`**: `pm list packages --user 0`, para que Android 14 no mezcle los paquetes de otros usuarios.

**Evidencia:** 4.021 tests; los mismos 23 fallos y 548 skips antes y después, sin fallos nuevos (casos de filesystem/symlinks que Windows rechaza).

## Por qué es diferente

No es un fork “actualizado” sin más: son **correcciones concretas** en el launcher, **seguridad** en los addons y **robustez** en las herramientas, cada una con su evidencia de pruebas. Pero insisto: es mi TV, mi capricho y mi logro personal. No es un producto comercial.

## Estado

- Rama de mejoras: `fix/launcher-defects-uninstall-and-stalls`.
- Base: `main`, siguiendo el upstream.
- Uso: mi Android TV. Sin soporte, sin garantías, sin venta.
- Si algo de esto le sirve a alguien, bienvenido; el crédito del proyecto base es de Gathin23.

## Licencia

MIT, la misma del proyecto original. La tipografía Outfit conserva su SIL OFL 1.1. Ver `LICENSE`.
