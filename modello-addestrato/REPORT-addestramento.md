# Report — addestramento THECATT sulla registrazione del 21/11/2026

## La registrazione (verificata, non assunta)

`aim-2026-11-21_14-11-12.csv` — formato prisma-aim, 7.350 frame + 308 eventi
(94 attacchi, 43 hit), sensibilità 0.5 costante, tutti i bersagli giocatori
(`tk='p'`, `th`=1.8, `tw`=0.6).

- **Convenzione angolare risolta dai byte, non assunta.** Le colonne `tyc`/`tpc`
  NON sono rotazioni assolute: sono il **DELTA dalla camera corrente al centro
  corpo del bersaglio** `(tx, ty+th/2, tz)`. Verificato sui frame stabili
  (td∈[2,6], n=2615): errore yaw **0.00046°**, pitch **0.00039°** — esatto.
  In altre parole `tyc/tpc` *sono già* le feature `[0],[1]` (totalDelta) di
  CombatSample. `tye/tpe` (che dovrebbero essere l'occhio) sono inaffidabili
  (4.7° / 7° di errore) e vengono ignorate.
- 2.470 tick → **40 segmenti** di fight (1.207 tick) → **1.127 sample**
  CombatSample (i 2 estremi di ogni segmento scartati: servono prev e next).
  Riferimento del run precedente: 39 / 1193 / 1115 — differenza di un segmento,
  stessa struttura. Conferma forte: **label max 53.15° identico** al riferimento.
- Pulizia con `configs/model_data.py` del repo (immutato): **1.035 tenuti (92%)**;
  scarti per step >30° (scatti/lag), bersaglio >90° (swing), distanza >5.5 blocchi.
- 23% dei sample è mano ferma sul bersaglio (label 0,0): fanno parte della tua
  mira e restano. 15 sessioni risultano su un lattice/sensibilità diversa
  (avviso del report, non bloccante).

## Split onesto

Validazione = **8 fight interi tenuti fuori** (243 sample), mai visti in
training (792 sample, 31 fight). Split per fight, non per riga: righe vicine
sono correlate, uno split per riga gonfierebbe i numeri.

## Risultati (L2 = loss DJL, media dei quadrati sommati per sample)

| Modello | val L2 (fight nuovi) | in-sample L2 (i tuoi 1035) | corr yaw / pitch (in-sample) |
|---|---|---|---|
| bundled 19KC8KP | **10.90** | 17.16 | 0.72 / 0.65 |
| bundled 21KC11KP | 10.50 | 17.66 | 0.69 / 0.68 |
| from-zero 100 epoch (ricetta `/models create`) | 14.90 | 8.26 | 0.86 / 0.86 |
| **THECATT (fine-tune 19KC8KP, lr 2e-3, 400 ep, BN ricalibrate)** | ~15.5 | **4.03** | **0.949 / 0.905** |

Letture oneste:

1. **Fedeltà (quello che hai chiesto, "paro paro"):** sui tuoi fight il modello
   riproduce la tua mano molto meglio del bundled — L2 in-sample **4.03** contro
   17.16, MAE yaw **0.997°** / pitch 0.945°, correlazione **0.949 / 0.905**
   contro 0.72 / 0.65. È il risultato migliore ottenuto (il modello consegnato
   nel run precedente era a 5.46 / 0.93).
2. **Generalizzazione (il rovescio, dichiarato):** su fight *nuovi* il bundled
   resta migliore (val 10.9 contro ~15.5 del fine-tune a 400 epoch). La curva di
   validazione peggiora oltre ~20 epoch — il modello si specializza sulla TUA
   mano a costo di flessibilità su situazioni diverse. È l'esatto compromesso che
   hai accettato: fedeltà, non vantaggio.
3. **Perché non from-zero:** con ~1.000 sample il from-zero resta indietro sia in
   val (14.9) sia in fedeltà (8.26) — conferma la regola del README: `improve`,
   mai `create`, su pochi dati.
4. **La ricetta del client** (100 epoch fissi, nessuna validazione) corrisponde al
   controllo from-zero: fedeltà 8.26. Le scelte che migliorano il risultato sono
   il fine-tune dal prior bundled, 400 epoch, e la ricalibrazione BN finale.
5. **Validazione piccola:** 8 fight / 243 sample — differenze di ±1 punto sono
   rumore; le gerarchie larghe (4 vs 17 vs ~15) no.

## Ricetta di training (ripetibile)

Base: pesi bundled `19KC8KP` (il default in-game, `Preset.AI`). Adam β(0.9,0.999)
ε1e-8, lr 2e-3 costante, batch 32 shufflati, loss L2 DJL, BatchNorm **congelate**
durante il fine-tune, 400 epoch su tutti i 1.035 sample, poi **ricalibrazione BN
esatta** (media/varianza di popolazione sui dati completi). Gradient check
analitico-vs-numerico passato (errore relativo peggiore **4.9e-07**, con la relu
lontana dal ginocchio; il ginocchio della relu è l'unica fonte di rumore nelle
differenze finite). Sweep lr (fedeltà in-sample a 400 ep): 1e-3 → 5.15, 2e-3 →
4.03, 3e-3 → 3.61; scelto **2e-3** come punto robusto (3e-3 spinge oltre ma con
val peggiore).

## Verifica del file esportato

`THECATT/tf-0000.params` — **50.775 byte** (identica dimensione dei bundled),
md5 `86b163ad07ece8a8a8b0d0f995e55813`:

- formato DJL@ MODEL_VERSION 1 decodificato e **ri-codificato byte-identico** sul
  bundled originale (prova di formato del writer);
- struttura (nomi / ordini / shape / layout dei 20 array + block_meta) **identica**
  al bundled;
- reload del file esportato nella replica numpy: forward massimo scarto **2.7e-06**
  (arrotondamento float32);
- risposte di sanity monotone e plausibili.

## Dichiarazioni

- Misurata: la **fedeltà alla tua mano sulla tua registrazione** (L2 / MAE /
  correlazione, con fight di validazione separati per la generalizzazione).
- **Non** misurato e **non** dichiarato: resa in gioco, vantaggi in fight, effetti
  su flag/bypass di qualsiasi anticheat.
- La registrazione grezza e i dati derivati **non entrano in git** (regola della
  casa): tutto vive nella cartella locale `addestramento/`, esclusa dall'indice.
