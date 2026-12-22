# Noxferion Radio — App Android Auto (Kotlin + Media3)

Proyecto nativo listo para compilar en Android Studio y probar en el coche con **Android Auto** (o en el PC con el **visor incluido**).

## Contenido
- `visor_android_auto.html` + `abrir_visor.bat`: **Visor / simulador para PC** (reproduce el directo real de `https://radio.neuro-os.es/live.mp3`, muestra la plantilla oficial de Android Auto y permite alternar con `https://neuro-os.es/coche.html` y modo Día/Noche).
- `app/src/main/java/es/neuroos/noxferionradio/NoxferionMediaService.kt`: Servicio `MediaLibraryService` (Media3 + ExoPlayer) compatible con Android Auto, con actualización de metadatos cada 12 s desde `https://radio.neuro-os.es/api/radio-status`.
- `app/src/main/java/es/neuroos/noxferionradio/MainActivity.kt`: Al abrir la app en el móvil carga tu reproductor de cristal `https://neuro-os.es/coche.html`.
- `app/src/main/res/xml/automotive_app_desc.xml`: Declaración oficial `<uses name="media" />` para Android Auto.
- `app/src/main/res/drawable/noxferion_logo.png`: Tu logo oficial.

## Cómo probarlo ahora en el PC
Haz doble clic en **`abrir_visor.bat`** (o abre `visor_android_auto.html` en Chrome/Edge).

## Cómo compilar el APK y probarlo en Android Auto real
1. Abre esta carpeta (`C:\Noxferion\AndroidAuto`) en **Android Studio** (JDK 17 incluido).
2. Deja que Gradle sincronice las dependencias (`media3-exoplayer` y `media3-session`).
3. **Probar en el PC con el emulador oficial de Google**:
   - Instala **Android Auto Desktop Head Unit (DHU)** desde *SDK Manager → SDK Tools*.
   - Conecta tu móvil Android con la app instalada y ejecuta:
     `adb forward tcp:5277 tcp:5277`
     `desktop-head-unit.exe`
4. **Generar APK**: *Build → Build Bundle(s) / APK(s) → Build APK(s)*.
5. **En el coche**: en los ajustes de Android Auto activa *Modo desarrollador → Orígenes desconocidos* para ver **Noxferion Radio** en el cajón de apps (o súbela a Google Play en categoría *Audio/Media*).

