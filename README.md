# Unlimited Video Recorder (Android)

App Android in Kotlin per registrare video **senza limite di durata o dimensione** del file, **senza audio**.

## Come funziona

Una singola registrazione video su Android si scontra con due limiti reali:

- il limite **4 GB** del file system FAT32 (tipico su SD card / alcune memorie esterne);
- il limite **32-bit** degli offset del contenitore MP4, che diventa fragile oltre i ~4 GB.

Per aggirarli, l'app **non** scrive un unico file gigantesco: registra una **sessione** composta da N **segmenti** MP4 consecutivi, ruotando file ogni:

- ~3 GB **oppure**
- 10 minuti

(qualunque condizione si verifichi per prima). I valori sono in `RecordingService.MAX_SEGMENT_BYTES` / `MAX_SEGMENT_DURATION_NANOS` — modificali a piacere.

Ogni sessione finisce in **`Movies/UnlimitedRecorder/<YYYYMMDD-HHmmss>/`** (sulla memoria interna pubblica, indicizzata dal MediaStore → **visibile in Galleria**):

```
Movies/UnlimitedRecorder/20260529-143012/
    UnlimitedRec_20260529-143012_seg_001.mp4
    UnlimitedRec_20260529-143012_seg_002.mp4
    ...
```

I file **sopravvivono alla disinstallazione** dell'app e ogni segmento compare come video singolo in Galleria.

Tra un segmento e il successivo c'è una **piccola pausa di pochi decimi di secondo** (CameraX usa una sola `VideoCapture` istanza, deve finalizzare il file prima di aprire il successivo). È il prezzo da pagare per restare sotto i limiti.

Per ricomporre i segmenti in un unico file su PC:

```bash
# crea una lista e concatena senza riencode
printf "file '%s'\n" segment_*.mp4 > list.txt
ffmpeg -f concat -safe 0 -i list.txt -c copy output.mp4
```

## Caratteristiche

- **Solo video**, niente audio (nessun permesso microfono richiesto).
- Camera posteriore, qualità FHD con fallback HD.
- **Foreground service** con `foregroundServiceType="camera"`: la registrazione continua se chiudi l'app o spegni lo schermo.
- **WakeLock parziale** durante la registrazione per evitare che il sistema metta in pausa il processo.
- Notifica persistente con stato (segmento corrente, secondi, MB scritti).
- File scritti via **MediaStore** nella cartella pubblica `Movies/UnlimitedRecorder/<sessione>/`: **nessun permesso storage richiesto** su Android 10+ (scoped storage). Su Android 9 e precedenti l'app chiede `WRITE_EXTERNAL_STORAGE`.

## Permessi richiesti a runtime

- `CAMERA`
- `POST_NOTIFICATIONS` (Android 13+)
- `WRITE_EXTERNAL_STORAGE` (solo Android ≤ 9)

## Build

1. Apri la cartella in **Android Studio** (Giraffe / Koala o più recente, AGP 8.5+).
2. Al primo "Sync" Android Studio genera automaticamente i file mancanti del Gradle Wrapper (`gradlew`, `gradlew.bat`, `gradle-wrapper.jar`). Se preferisci farlo a mano da terminale:

   ```bash
   gradle wrapper --gradle-version 8.7
   ```

3. Build → **Make Project**, poi Run sul dispositivo (USB debugging attivo). Per un APK installabile: `./gradlew assembleRelease` (firmalo o usa `assembleDebug` per testarlo subito).

## Struttura

```
app/src/main/
├── AndroidManifest.xml
├── java/com/example/unlimitedrecorder/
│   ├── MainActivity.kt        UI sottile + permessi + bind al service
│   └── RecordingService.kt    LifecycleService che possiede CameraX e i segmenti
└── res/
    ├── layout/activity_main.xml
    └── values/{strings,themes}.xml
```

## Personalizzazioni veloci

| Cosa | Dove |
|---|---|
| Soglia dimensione segmento | `RecordingService.MAX_SEGMENT_BYTES` |
| Soglia durata segmento | `RecordingService.MAX_SEGMENT_DURATION_NANOS` |
| Qualità video | `QualitySelector.from(Quality.FHD, …)` in `initCameraX()` |
| Camera anteriore | `CameraSelector.DEFAULT_FRONT_CAMERA` in `provider.bindToLifecycle(...)` |
| Cartella output | `getExternalFilesDir(...)` in `startRecording()` |
