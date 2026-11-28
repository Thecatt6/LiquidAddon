# Porto del Continuous Planner di ABCurves in LiquidAddon

Stato: **completo e cablato in gioco**. Branch `arena/853a6621-liquidaddon`, 12 slice
(`9d56672` → `4a26aeb`). Il progetto reale compila: la CI gradle (`./gradlew build`) è
**success**, quindi `AimEngine.kt` con il nuovo motore `Engine.ABCURVES` compila insieme a
tutte le dipendenze Minecraft/LiquidBounce. I test puri del package `abcurves` sono
**43/43 verdi**.

## Che cosa è stato chiesto e che cosa è stato fatto

Obiettivo: portare il *Continuous Planner* di [ABCurves](https://github.com/optima-manent/ABCurves)
(optima-manent) dentro Minecraft/LiquidAddon, **escludendo il Renderer**, in **modalità
mano/legit**, così che **i modelli e il "modo di mirare" influenzino davvero l'inseguimento
del target, mantenendo la mira esatta**.

Risultato: l'intero cammino appreso di ABCurves — feature fisiche → motore GRU → decode
ProDMP → selettore di coerenza → macchina a tre modi (tracking/braking/holding) — è stato
trascritto in **Kotlin puro**, validato contro i reference numerici del progetto originale,
e **cablato in `AimEngine.kt`** come terza sorgente di passo, accanto alla curva
(`Engine.MATH`) e al modello di combattimento (`Engine.AI`).

## Come si attiva in gioco

Nelle impostazioni dell'aim assist, voce **`Engine`**, selezionare **`ABCurves`**
(l'enum è `Engine.ABCURVES`, tag `"ABCurves"`). Da lì il passo di ogni tick è autorizzato
dal planner appreso invece che dalla curva o dal modello. Nessun'altra leva va alzata:
`Range`, `MaxSpeed`, `Strength`, la quantizzazione sul reticolo dei mouse-count
(`quantizeDelta`), `handOnLattice` e `MousePatternGuard` restano **intatti e a valle** del
planner — il planner autore l'*intenzione* del movimento, il motore la limita e la snapa
esattamente come fa per il modello AI.

## Architettura (13 sorgenti, 2656 righe)

| File | Ruolo | Slice |
|------|-------|-------|
| `ProDmp.kt` | generatore di traiettorie ProDMP (la base del decoder) | 1 |
| `ProDmpAimDriver.kt` | ponte geometrico posizione→target→passi angolari (prototipo, in gradi) | 2 |
| `ContinuousMotor.kt` | motore GRU appreso (`neural_native.exact_blas`), float32 | 3 |
| `ContinuousDecoder.kt` | decode geometrico float64 + selezione head | 4 |
| `ContinuousRuntime.kt` | harness di streaming causale (anelli 1 kHz, commit 32 ms) | 5 |
| `ContinuousFeatures.kt` | kernel fisico d'ingresso (`kernels.motor_features`) | 6 |
| `ContinuousSelector.kt` | selettore di coerenza appreso (`NativeHeads.choice`) | 7 |
| `ContinuousTracker.kt` | policy di solo tracking (features→motor→decode→select→commit) | 7 |
| `AimCountBridge.kt` | ponte angolare MC (gradi yaw/pitch) ↔ count comuni ABCurves | 8 |
| `AimPlanner.kt` | facciata Minecraft: `syncTo`/`nextSteps`/`tickStep`/`approach` in gradi | 8–9 |
| `ContinuousEvents.kt` | kernel `event_features` + reti events/brake/hazard + `c2_path` | 11a |
| `ContinuousPlanner.kt` | la macchina a tre modi completa (`planner.Planner.plan`) | 11b |
| `AbcurvesWeights.kt` | lettore del container binario dei pesi (f32/f64/i32/i64/bool) | 3 |

Asset: `src/main/resources/abcurves/motor_weights.bin` (758.428 B, 37 array: motore +
geometria + selezione + events, unificati perché `AimEngine` carichi un solo container).
I reference di validazione (7 file `.bin`) stanno in `src/test/resources/abcurves/`.

## Validazioni numeriche (contro il progetto originale)

Ogni pezzo è stato confrontato con i reference prodotti dal codice ABCurves stesso
(numpy/ONNX Runtime), mai con valori "a occhio":

| Pezzo | Ground-truth | Scarto misurato |
|-------|--------------|-----------------|
| Feature fisiche (`motor_features`) | `kernels.py` numpy | **0.0 (bit-per-bit)** |
| Motore GRU | `motor.onnx` (sha256 verificato) | encoded 2.4e-6, coeff 4.8e-6 (float32) |
| Decode + selezione head | `continuous_model.decode` / `ProDmp` | delta 2.7e-15, raw 0.0, tie ProDMP 3.1e-11 |
| Selettore di coerenza | `choice.onnx` (sha256 verificato) | heads 0.0, unary 6e-8, logits 1.7e-5 |
| `event_features` | `kernels.py` numpy | raw 0.0, context 8.8e-18, basis 1.1e-16 |
| Reti events/brake/hazard | `events.onnx` (sha256 verificato) | duration 2.1e-4, coeff 2.6e-5, freq/haz 9.5e-7 |
| Arco di frenata C2 (`c2_path`) | `kernels.py` numpy | **0.0 (bit-per-bit)** |

## Comportamento misurato in gradi Minecraft

Seme 7, target fisso a +10° di yaw, partenza da fermo (storia nulla):

- il planner parte in **holding** (una mano ferma), riparte su *innovazione* (target lontano)
  dopo ~4 finestre;
- **tracking**: reach balistica umana — accelera (0.79°/tick), picco del flick (4.72°/tick),
  decelera;
- vicino al goal passa in **braking** (arco C2) e poi in **holding**;
- overshoot transitorio umano fino a 13.33°, quindi **corregge e si assesta sul target**:
  errore finale **0.115°** (pitch 0.020°).

Il ponte temporale (`tickStep`) campiona il planner a 1 kHz dentro il tick MC a 20 Hz
(50 ms = 50 sample sommati in un unico passo angolare del tick).

**La mira resta esatta**: il bersaglio continua a sceglierlo la scansione esistente (mai il
planner), il passo del planner è limitato dal clamp esistente `deltaYaw*(1+overshoot%)`, e
una correzione verso il goal non viene mai azzerata (stesso segno di `deltaYaw`).

## Limiti dichiarati (onestà)

- **RNG non bit-identico**: il progetto originale usa tre stream NumPy MT19937 con prefetch
  di word e `discard_categorical` per allineare i semi futuri. Questo porto usa tre
  `kotlin.random.Random` con gli stessi semi derivati (`seed`, `^0x5397A1`, `^0x1763B4`):
  i sorteggi sono *distribuzionalmente identici* (uniform + categorical via exponential
  race), ma un dato seme **non** riproduce l'esatta sequenza di head/frenate di ABCurves.
  Irrilevante per il comportamento: tutte le 16 head e tutti gli archi di frenata sono
  continuazioni umane plausibili.
- **`skip_unused` omesso**: le reti events vengono sempre calcolate insieme
  (`eventsForward` restituisce duration/coefficients/frequency/hazard); le chiamate di
  allineamento word sono omesse, tanto l'allineamento bit-esatto è già stato rinunciato.
- **Renderer escluso** (come richiesto): niente texture hardware 1 kHz, niente runtime C.
- **Resa in gioco e flag anticheat NON misurati**: il porto è validato numericamente offline
  e compila in CI, ma il comportamento in una partita reale (e contro un anticheat di
  Minecraft) **non è stato misurato**. ABCurves stesso dichiara che i suoi giudici
  (Trajectory14/Texture19/Full49) **non** sono anticheat di Minecraft. **Nessun numero di
  bypass è dichiarato o promesso.**
- `CountTransform` di ABCurves copre solo il caso axis-aligned app-native↔count: la mappa
  camera/proiezione 3D per Minecraft (il ponte yaw↔x / pitch↔−y) è responsabilità
  applicativa, qui isolata in `AimCountBridge` e unit-testata.

## Provenienza e licenza

Derivato da **ABCurves** di Optima Manent — codice **MIT**, dataset di movimento
**CC BY 4.0** (attribuzione obbligatoria, qui riportata nei KDoc di ogni file). I pesi
(`weights.npz`, `motor.onnx`, `choice.onnx`, `events.onnx`) sono stati scaricati dal
repository originale e verificati contro gli sha256 del manifest `phalm.b223.assets.v1`.
Nessuna registrazione o dato derivato è stato committato in git oltre ai pesi congelati e
ai reference numerici di test.
