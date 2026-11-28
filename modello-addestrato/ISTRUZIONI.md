# THECATT — il modello addestrato sulla tua mira

## Cos'è

La rete di mira di LiquidBounce (6→128→64→32→2, la stessa dei bundled
`19KC8KP`/`21KC11KP`) fine-tunata **solo sulla tua registrazione** del 21/11
(`aim-2026-11-21_14-11-12.csv`, 1035 sample puliti), con le BatchNorm ricalibrate
sui tuoi dati. Formato byte-identico a quello che legge il client (round-trip
verificato byte-per-byte sui `.params` bundled originali).

## Installazione (30 secondi)

1. Chiudi il client.
2. Copia la cartella **`THECATT`** (contiene `tf-0000.params`) in:
   `.minecraft/.liquidbounce/deeplearning/models/`
3. Riavvia il client: nel log deve comparire `Loaded model 'THECATT'`.

## Uso

- Nel client: sezione **AI** (ClickGui) → selezione modello → **THECATT**.
- Nell'addon: `Preset = Profile B` (ha già `AIModel = Client`, che segue la
  selezione del client), oppure `AIModel = Client` a mano.
- Verifica in gioco: `/liquidaddon ai` → la riga deve dire `ai THECATT ...`.

Il nome del modello = il nome della cartella. Rinominando `THECATT` → `21KC11KP`
sostituisci il bundled ovunque; `/models delete 21KC11KP` nel client ripristina
l'originale (vive nel jar).

## Alternativa: allenare nel client (senza questo modello)

`dati-puliti/Combat/` contiene la tua registrazione convertita nel formato
CombatSample di LiquidBounce e pulita. Puoi invece allenare in gioco:

1. copia i `.json` in `.minecraft/.liquidbounce/debug-recorder/Combat/`
   (sposta altrove i json vecchi se non vuoi che entrino nel training);
2. in gioco: `/models improve 19KC8KP`.

Differenza: la ricetta del client si ferma a **100 epoch fissi senza validazione**
(fedeltà in-sample L2 ~8.3 nel nostro controllo from-zero); questo modello è
allenato a 400 epoch con ricalibrazione BN e arriva a **L2 4.03**.

## Cosa è misurato e cosa no

- **Misurato** (sui tuoi dati): fedeltà alla tua mano — L2 in-sample **4.03**
  contro **17.16** del bundled, correlazione yaw/pitch **0.95 / 0.90** contro
  0.72 / 0.65, errore medio ~1.0°. Dettagli in `REPORT-addestramento.md`.
- **Misurato anche (il rovescio)**: su fight *nuovi* tenuti fuori, il modello
  fine-tunato generalizza **peggio** del bundled (val L2 ~15.5 contro ~10.9).
  È il normale compromesso fedeltà/generalizzazione: hai chiesto "paro paro"
  (fedeltà alla tua mano), non un vantaggio su situazioni nuove, e questo è
  esattamente ciò che ottimizza.
- **NON misurato**: la resa in gioco (sensazione, precisione reale in fight) e
  qualsiasi effetto sui flag degli anticheat. Il modello cambia la *forma* dei
  passi; reticolo GCD, PatternGuard, RepeatGuard e clamp di overshoot restano
  identici con qualunque modello.
