# Plan · Anti win-trade v2 + canal de staff `#ranked-control`

Estado: **BORRADOR para revisión de Codex y OK de Felix** (2026-11-24). Nada construido.
Origen: ticket #0072 (el 2.º de Season 4 SINGLES acusa de wintrade al 1.º). El diagnóstico no encontró pruebas
porque `battle_records` no guarda turnos, duración, ELO antes/después ni quién se rindió. Felix pidió «Plan completo».

Principio que no cambia: **nada castiga solo**. El v1 (2.2.40, vivo) sigue anulando en automático solo sus dos casos
objetivos (4.ª partida de la pareja en 24 h, misma IP). Todo lo nuevo de este plan **mide, puntúa y avisa**; quien
decide es el staff, y cada decisión queda registrada con nombre.

## 0. Hechos comprobados (24-11, código de `feat/tienda3` 2.3.35 y BD viva)

- `MatchResult` ya lleva `battleLog` (copia de `PokemonBattle.battleLog`), `turnCount`, `hpRemaining` y
  `faintedCounts`, pero solo los rellenan `CobblemonEventListener` (victoria, huida) y parte de `TurnTimerService`.
  Los otros puntos que crean un `MatchResult` (BattleTimerService, PlayerTimerService, DeathListener,
  PlayerConnectionListener, AdminCommand) los dejan vacíos. Nada de esto se guarda en BD.
- `EndHandler.handle` conoce el ELO de antes y el cambio aplicado solo dentro de `if (rated)`; hoy solo va al log.
- `EndReason`: BATTLE_END, FORFEIT (rendición voluntaria), TIMEOUT, DISCONNECT, DEATH, ADMIN_CANCEL, DRAW.
- v1: tablas `wt_<scope>_log|pair|retained|snapshot|snapshot_done` (scope `red` en Kanto/Kalos, `pruebas` en
  Pruebas, que **comparte la BD `cobbleranked`**). Una transacción por partida con bloqueo compartido de la fila de
  temporada; lista de retenidos congelada al cerrar; solo la autoridad de `red` paga (`esServidorDePago`).
- Pago de temporada: `SeasonManager.endCurrentSeason` → CAS `markEndedIfActiveByName` → archivo →
  `distributeSeasonRewards` (por formato, `eligibleTop` salta retenidos y los de debajo suben) →
  `markRewardsDistributed`; al arrancar, `reconcileLastEndedSeasonRewards`. Los premios caen en `pending_rewards`
  y, desde 2.3.x, en billetes del Buzón. Rangos con premio: 1, 2-3, 4-5, 6-10, 11-25, 26-50, 51-100.
- Volumen real: 70-150 partidas ranked al día (pico 154 el 22-11). `wt_red_log`: 211 filas en 2,5 días, 2 anuladas.
- Season 5: 2026-11-22 → **2027-01-20**. Es la primera temporada que este plan puede vigilar entera.
- Bot «Alertas SC» (`E:/PROYECTOS-MC/SCAvisosPrivados`, Node 20, discord.js 14, Docker en Hetzner): ya tiene un pool
  MariaDB (`scpd_bot`, esquema `sctickets`), botones con `customId` `tk:<acción>:<id>`, `esStaff(member)`, freno de
  límites de Discord (`tickets/freno.js`) y tests con `node --test`. Crea canales pero no pone permisos. Tiene dos
  ramas de otras conversaciones sin desplegar (`feat/tickets-auto`, `feat/tickets`). Reiniciarlo pide OK de Felix.
- `sclogin.conexion(uuid, ip, red, ts)`: `red` = la IPv4 completa o el /64 de IPv6, en bytes crudos.
- SCShowdownNode ya escribe el protocolo crudo de cada PvP en `logs/scshowdown-combates/<fecha>.log` (7 días). No se
  usa aquí: el mod ya tiene `battle.battleLog` en memoria al acabar la partida.

## 1. Arquitectura

```
CobbleRanked (mod, Kanto/Kalos/Pruebas)        Bot Alertas SC (Hetzner)               Discord
  al acabar cada partida                         módulo nuevo src/ranked/*
  └─ INSERT wt_<scope>_match (+ _match_log) ───► lee filas nuevas cada 15 s
                                                 calcula señales y puntuación
                                                 └─ INSERT wt_<scope>_score ─────────► tarjeta / alerta / resumen
  cada 30 s (autoridad del scope)                botones del staff ◄─────────────────── Revisar · Limpio · Anular
  └─ aplica wt_<scope>_review pendientes ◄────── INSERT wt_<scope>_review
  al cerrar la temporada
  └─ ajusta ELO, congela, espera podio ◄──────── UPDATE wt_<scope>_podium (aprobado) ◄─ Aprobar podio · Excluir
  └─ paga (ruta actual, sin cambios)
```

Decisiones de diseño y por qué:

1. **El mod solo apunta hechos y aplica decisiones; el análisis vive en el bot.** Un mod Fabric solo entra en
   producción en el reinicio diario; los umbrales habrá que afinarlos muchas veces. El bot se cambia sin tocar las
   regiones, y las consultas pesadas (concentración de rivales, redes) no corren en el servidor de juego.
2. **El único contrato mod ↔ bot son tablas de la BD `cobbleranked`.** Sin HTTP ni webhook desde el servidor de
   juego: no hay hilos de cliente HTTP que cerrar (el fallo de CustomGTS) ni URL secreta en la config del mod.
3. **Publica el bot, no un webhook.** Los botones necesitan mensajes del propio bot. No hace falta ninguna URL.
4. **El bot nunca paga ni toca ELO.** Solo escribe en `score`, `review`, `podium` y `podium_excl`. Lo peor que
   puede hacer un bot comprometido es marcar/excluir o aprobar un podio; no puede crear dinero ni premios.
5. **Anular una partida no reescribe el ELO en caliente.** `EndHandler` guarda estadísticas con valores absolutos
   (lee → calcula → escribe); un segundo escritor a mitad de temporada puede perder una de las dos escrituras. El
   ajuste se apunta en `elo_adj` y se aplica **una vez, justo después del cierre de temporada**, cuando el propio
   v1 ya garantiza que no entra más ELO. Efecto: la clasificación en vivo no cambia al anular; la clasificación
   final y los premios sí salen corregidos. El informe del podio enseña siempre el «ELO corregido».
6. **Con revisión de podio, la temporada entera espera el visto bueno** (no solo el top 10): si se excluye a alguien
   los de debajo suben y pueden cambiar de tramo de premio, así que pagar antes los puestos 11-100 pagaría tramos
   equivocados. Un visto bueno por temporada (los tres formatos en un informe).

## 2. Tablas nuevas (BD `cobbleranked`, prefijo `wt_<scope>_`)

Todas con el mismo patrón del v1: `ensureSchema` por scope, DDL acotado, `CREATE TABLE IF NOT EXISTS`, índices
tolerando «ya existe», SQL parametrizado. Escribe el usuario `sc_juego` (mod) salvo donde se indica.

**`match`** — una fila por partida terminada con dos jugadores (ranked, casual y random; también empates).
`seq BIGINT AUTO_INCREMENT UNIQUE` (cursor del bot) · `match_id VARCHAR(64) PK` · `season_name` · `format` ·
`type` · `region` (`main.serverId`) · `started_at`, `ended_at` (ms) · `turns INT` · `end_reason VARCHAR(16)` ·
`winner_uuid`, `loser_uuid` (NULL en empate; entonces `uuid_a`/`uuid_b`) · `uuid_a`, `uuid_b` (ordenados, como
el v1) · `rated TINYINT` · `voided TINYINT`, `void_reason` (veredicto del v1) · `w_elo_before`, `w_elo_after`,
`l_elo_before`, `l_elo_after` (NULL si no puntuó) · `w_alive`, `l_alive` (Pokémon en pie) · `w_hp_pct`,
`l_hp_pct` (vida restante del equipo, 0-100) · `w_team`, `l_team` (JSON corto: especie, forma, objeto) ·
`log_stats TEXT` (JSON, ver §3.2) · `created_at`. Índices: `(uuid_a, uuid_b, ended_at)`, `(season_name, ended_at)`,
`(winner_uuid, season_name)`, `(loser_uuid, season_name)`.

**`match_log`** — `match_id PK`, `created_at`, `log MEDIUMBLOB` (protocolo de Showdown en gzip, tope 256 KB; si
pasa, se corta por el principio y se marca `truncated=1`). Se conserva la temporada en curso + 30 días tras su
cierre; la autoridad purga al arrancar, de 2 000 en 2 000.

**`score`** (escribe el bot) — `match_id PK`, `score TINYINT`, `signals TEXT` (JSON: señal → puntos y dato),
`rules_version VARCHAR(16)`, `scored_at`.

**`review`** (escribe el bot o `/rankedadmin`; aplica el mod) — `id BIGINT AUTO_INCREMENT PK`, `match_id`,
`action VARCHAR(16)` (`REVISAR`, `LIMPIO`, `ANULAR`, `RESTAURAR`), `staff_id VARCHAR(32)` (id de Discord o
`mc:<uuid>`), `staff_name`, `reason VARCHAR(255)`, `created_at`, `applied_at` (NULL = pendiente),
`result VARCHAR(32)` (`OK`, `FUERA_DE_PLAZO`, `SIN_CAMBIO`, `ERROR`), `applied_by` (región). Solo se añaden
filas; nunca se borran ni se editan salvo `applied_at/result/applied_by`. Es el registro de quién decidió qué.

**`elo_adj`** — `match_id`, `uuid`, `season_name`, `format`, `delta INT`, `applied TINYINT DEFAULT 0`,
`created_at`, PK `(match_id, uuid)`.

**`podium`** — `season_name PK`, `state VARCHAR(16)` (`AJUSTANDO` → `PENDIENTE` → `APROBADO` → `PAGADO`),
`closed_at`, `adjusted_at`, `approved_at`, `approved_by`, `auto_approved TINYINT`, `paid_at`.

**`podium_excl`** — `season_name`, `uuid`, `reason`, `staff_id`, `staff_name`, `created_at`, `removed_at`,
PK `(season_name, uuid)`. Excluir vale para los tres formatos de esa temporada.

Permisos de BD: `scpd_bot` recibe `SELECT` sobre `wt_%_match`, `wt_%_match_log`, `wt_%_log`, `format_stats`,
`seasons`, `player_stats`; `SELECT, INSERT, UPDATE` sobre `wt_%_score`, `wt_%_review` (UPDATE no hace falta:
solo INSERT), `wt_%_podium` (solo columnas de aprobación) y `wt_%_podium_excl`; y `SELECT (uuid, red, ts)` por
columnas sobre `sclogin.conexion` (nunca `ip`). Se aplica con `sudo -u mysql mariadb` y queda en
`SCAvisosPrivados/docs/ranked-grants.sql`. El estado propio del bot (cursor, id de mensaje de cada tarjeta) va en
su esquema `sctickets`, tablas `rc_cursor` y `rc_tarjeta`.

## 3. Fase 1 — El mod apunta cada partida (CobbleRanked 2.4.0)

Sin cambio de comportamiento para el jugador. Es lo primero que sale porque los datos empiezan a acumularse.

### 3.1 Captura
- `MatchTelemetry` (clase nueva en `feature/battle/`): se construye en `BattleCoordinator.endMatch` con el `Match`,
  el `MatchResult` y el veredicto del v1, y `EndHandler` le añade el ELO antes/después cuando `rated`.
- Un ayudante único `MatchResults.from(battle, …)` rellena `turnCount`, `battleLog`, `hpRemaining`,
  `faintedCounts` y la vida máxima del equipo en **todos** los puntos que crean un `MatchResult` (12 sitios).
- La escritura va **después** de todo el cierre (ELO, premios, traslado), en `modScope` + IO, con tope de 5 s,
  `INSERT IGNORE` por `match_id`. **Si falla solo se apunta en el log**: jamás retrasa ni cambia un pago. Queda
  fuera de la transacción del v1.
- Al apagar: las escrituras ya encoladas tienen 3 s; las que no entren se pierden (es telemetría, se acepta).

### 3.2 `log_stats` (resumen del registro de Showdown, calculado en el mod, fuera del hilo del servidor)
Por jugador: `moves`, `switches`, `noEffect` (`|-immune|`, `|-fail|`, `|-notarget|`, `|cant|`), `statusMoves`
(movimientos sin daño), `dmgDealtPct` (suma de vida quitada al rival), `forfeitTurn` (turno de la rendición) y
`firstFaintTurn`. Analizador puro (`ShowdownLogStats.kt`), sin dependencias del juego, con tests sobre registros
reales.
- **Paso previo obligatorio:** antes de escribir el analizador, capturar en Pruebas 3 registros reales de
  `battle.battleLog` (victoria normal, rendición, desconexión) y guardarlos como fixtures de test. Si el registro
  de Cobblemon no trae las líneas `|move|`/`|switch|`, el plan B es leer el protocolo de
  `SCShowdownNode.BattleProtocolLog` (misma información, ya en disco) y `log_stats` se calcula en el bot.

### 3.3 Config (`battle.yaml`, bloque `antiWinTrade`)
```yaml
telemetry: { enabled: true, storeLog: true, logKeepDaysAfterSeason: 30 }
staffReview: { enabled: false, pollSeconds: 30 }     # fase 4
podium: { enabled: false, autoApproveHours: 72 }     # fase 5; el número lo decide Felix
```

### 3.4 Comando
`/rankedadmin historial <jugador> [rival] [n]`: últimas partidas (o las de la pareja) con fecha relativa, formato,
resultado, ELO ±, turnos, duración, motivo de fin, vida restante y puntuación si el bot ya la puso. Solo lectura,
fuera del hilo del servidor, misma permisología que `/rankedadmin wintrade`.

### 3.5 Pruebas que cierran la fase
- JUnit: `ShowdownLogStats` con los fixtures; `MatchTelemetry` para cada `EndReason` (incluido empate y partida
  anulada por el v1); SQL de `match` en SQLite en memoria (insert idempotente).
- `/rankedadmin wintrade prueba` ampliada: escribe y relee una fila `match` en un scope `zz…` y la borra.
- En Pruebas (scope `pruebas`): una partida real con el cliente-bot → fila con turnos > 0, duración coherente,
  ELO antes/después que cuadra con la línea `[Elo]` del log, y `match_log` que se descomprime.
- Arranque sin excepciones del mod en Pruebas; 91 tests actuales siguen verdes.
- Codex: revisión del diff contra lo vivo (obligatoria antes de Kanto/Kalos). No toca dinero: una ronda + cierre.
- Producción: Kanto y Kalos juntas con `aplica_al_reiniciar.sh`; tras el reinicio, filas `wt_red_match` con
  `region` de las dos regiones.

## 4. Fase 2 — Motor de señales en el bot (modo observación)

Módulo `src/ranked/` en SCAvisosPrivados, rama propia `feat/ranked-control` salida del commit de producción.
En esta fase **no publica nada en Discord**: solo puntúa y guarda en `score`.

### 4.1 Señales (por partida; pesos iniciales en `data/ranked/reglas.json`, recargable sin reiniciar)

| Clave | Qué mira | Puntos iniciales |
|---|---|---|
| `rendicion_rapida` | FORFEIT con `turns` ≤ 3 / ≤ 6 | 25 / 15 |
| `rendicion_sano` | FORFEIT con `l_alive` ≥ `w_alive` o `l_hp_pct` ≥ 70 | 25 |
| `juego_pasivo` | el perdedor: ≥ 50 % de acciones sin efecto o cambios, y `dmgDealtPct` < 15 | 20 |
| `duracion_anomala` | < 60 s, o < 3 s por turno de media | 10 |
| `pareja_repetida` | 2.ª o 3.ª partida de la pareja en 24 h | 5 / 10 |
| `concentracion` | uno de los dos lleva > 15 % de sus partidas de la temporada contra el otro (mín. 10 partidas) | 15 |
| `victorias_de_uno` | > 25 % de las victorias del ganador en la temporada son contra este rival (mín. 12 victorias) | 15 |
| `red_compartida` | los dos han usado la misma `red` en los últimos 30 días (la misma IP en la partida ya la anula el v1) | 30 |
| `cuenta_alimentadora` | perdedor con < 20 partidas en la temporada y ≥ 60 % de sus derrotas contra este ganador (mín. 4) | 25 |
| `suelo_elo` | el perdedor está en el suelo de ELO: perder no le cuesta nada | 10 |
| `ventana_final` | últimas 48 h de la temporada y alguno está en el top 10 del formato o a < 50 ELO de él | ×1,5 al total |

Total con tope 100. Umbrales iniciales: **≥ 40 sospechosa** (borde naranja), **≥ 70 alerta** (mención);
en `ventana_final` la alerta baja a ≥ 50. Cada puntuación guarda `rules_version`: al cambiar las reglas se puede
repuntuar el histórico y comparar.

`juego_pasivo` arranca con **peso 0** («se mide, no suma») hasta tener dos semanas de datos y ver su distribución
real: es la señal con más riesgo de falso positivo (equipos de muro, tóxico, relevos).

### 4.2 Pruebas que cierran la fase
- `node --test`: cada señal con filas de ejemplo (caso que salta, caso límite que no salta), tope 100,
  multiplicador, datos nulos (partida sin `log_stats`, sin ELO).
- Los dos casos reales de Season 4 que motivaron el v1 (11-0 en dos días, 8-0 en 1,5 h), reconstruidos como
  fixtures, deben dar alerta; una muestra de 50 partidas normales de Season 5, ninguna alerta.
- **Calibración:** tras ≥ 7 días de datos de la fase 1, informe para Felix con la distribución de puntuaciones
  (cuántas sospechosas y alertas al día habría habido). Objetivo: ≤ 5 alertas al día en días normales. Los pesos se
  ajustan antes de encender Discord.
- El lector usa el cursor `seq`; reinicio del bot a mitad = no repite ni se salta filas (test con BD de prueba).

## 5. Fase 3 — Canal `#ranked-control`

- **Canal:** lo crea Felix (o un director) con permisos de ver solo para Profesores, Directores y Owner; el bot solo
  necesita ver, escribir, adjuntar y mencionar el rol. Su id va en `.env` (`RANKED_CANAL`). Para ensayar, scope
  `pruebas` publica en el canal de pruebas de diseño (`RANKED_CANAL_PRUEBAS`), nunca en el real.
- **Tarjeta por partida** (una imagen PNG compuesta en el bot + un embed mínimo): cabezas y nombres de los dos,
  ganador en verde y perdedor en rojo, formato, ELO antes → después (±), turnos, duración, motivo de fin, vida
  restante, los dos equipos en miniatura. Borde gris normal; **naranja + motivos** si ≥ 40; **rojo** si ≥ 70.
  - El diseño de la tarjeta lo hace Codex (una lámina con los tres estados); Claude la revisa y la construye.
  - Sprites y cabezas: la misma fuente que ya usa el portal (`E:/cobblemon-web`); se comprueba que cubre todas las
    formas de la lista de especies usadas en Season 5 (script, no muestra). Sin sprite → nombre en texto.
  - Partidas normales: sin botones. Sospechosas: botones `rk:revisar:<match>`, `rk:limpio:<match>`,
    `rk:anular:<match>` (fase 4; hasta entonces sin botones).
- **Alerta aparte** con mención al rol configurado (`RANKED_ROL_MENCION`) cuando pasa el umbral: resumen de la
  pareja (historial entre ellos, cuántas en 24 h y en la temporada, señales) y enlace a la tarjeta. Sin repetir la
  misma pareja en 6 h y con tope de 4 menciones por hora; lo que sobra va al resumen.
- **Resumen diario** (un mensaje): partidas, sospechosas, alertas, revisiones pendientes, parejas más repetidas,
  jugadores con marcas del v1, movimientos en el top 10 de cada formato.
- **Ritmo:** cola de 1 mensaje/s por el freno existente (`tickets/freno.js`); un error vacío de Discord se trata
  como límite. Si el bot estuvo caído, al volver publica lo atrasado en orden, hasta 200 tarjetas; lo más viejo de
  eso se resume en un mensaje («N partidas sin tarjeta, míralas con `/rankedadmin historial`»).
- **Privacidad:** nunca una IP ni una red en Discord; solo «red compartida: sí (N días)».

Pruebas que cierran la fase: tests del compositor de la tarjeta (medidas, textos largos que bajan de letra en vez
de cortarse, equipos de 1 a 6); render de los tres estados enseñado a Felix; en el canal de pruebas, una partida
real de Pruebas produce su tarjeta en < 30 s; simulación de 300 filas de golpe sin `RateLimitError`; bot reiniciado
a mitad sin tarjetas duplicadas (`rc_tarjeta` con clave única `scope+match_id+tipo`).

## 6. Fase 4 — Decisiones del staff

- **Botones** (solo en tarjetas sospechosas y alertas):
  - **Revisar:** marca «en revisión por X» y responde solo a quien pulsa con el historial de la pareja, las últimas
    10 partidas de cada uno, las señales y el registro del combate legible como `.txt` adjunto.
  - **Limpio:** cierra la revisión; la tarjeta queda «✅ Limpio · X».
  - **Anular:** pide motivo obligatorio (ventana de texto) → fila `review` con `ANULAR`.
  - **Restaurar** (aparece tras anular, mientras la temporada siga abierta): deshace la anulación.
- **Quién puede:** `rolesRevisan` (Profesores, Directores, Owner) para Revisar/Limpio; `rolesDeciden` para Anular,
  Restaurar y el podio (propuesta: Directores y Owner; **lo decide Felix**). El bot comprueba el rol en cada clic
  (`esStaff` ampliado), no se fía de que el canal sea privado.
- **Qué hace el mod con `ANULAR`** (solo la autoridad del scope, cada `pollSeconds`, una transacción por fila):
  1. Bloqueo compartido de la fila de temporada, igual que el v1; si la temporada de la partida ya no es la activa
     → `result = FUERA_DE_PLAZO` (después del cierre se usa «Excluir del podio»).
  2. `UPDATE wt_log SET voided = 1, reason = 'STAFF' WHERE match_id = ? AND voided = 0` → cuenta como **una marca
     más para cada jugador**, con la misma regla del v1 (5 marcas = sin premio de temporada).
  3. Si la partida puntuó: dos filas `elo_adj` (al ganador se le quita lo que ganó; al perdedor se le devuelve lo
     que perdió), `INSERT IGNORE`.
  4. `applied_at`, `result = OK`, todo en el mismo COMMIT. Repetir la misma orden = `SIN_CAMBIO`.
  `RESTAURAR` hace lo contrario (solo si `reason = 'STAFF'` y el ajuste no está aplicado).
- **No se quita lo ya cobrado por victoria** (dinero, llave, caramelos de esa partida): propuesta de este plan;
  recuperarlo es tocar economía y lo decide Felix aparte.
- **Sin aviso al jugador al anular** en esta versión (lo decide el staff caso a caso); el jugador solo lo nota en
  la clasificación final. Si Felix quiere aviso, es un texto más en `WinTradeMessages`.
- El bot enseña el resultado cuando el mod lo aplica («Anulada · aplicada en Kanto») o el fallo.
- Respaldo sin bot: `/rankedadmin anular <match> <motivo>` y `/rankedadmin restaurar <match>` escriben la misma
  fila `review` con `staff_id = mc:<uuid>`.

Pruebas que cierran la fase: JUnit de la transacción (anular, repetir, restaurar, fuera de plazo, partida que no
puntuó, partida ya anulada por el v1, carrera con el cierre de temporada: o entra antes del cierre y la ve el
congelado, o queda fuera de plazo); tests del bot para roles (profesor no puede anular) y doble clic; ensayo de
punta a punta en scope `pruebas`. **Código delicado (decide premios): Codex revisa → arreglar → hasta «Sin
hallazgos», cierre `xhigh`.**

## 7. Fase 5 — Ajuste de ELO al cierre y pago retenido hasta el visto bueno

Solo con `podium.enabled: true`. Con `false`, el cierre de temporada es exactamente el de hoy.

Máquina de estados en `wt_<scope>_podium`, solo en la autoridad de pago (`esServidorDePago`); cada paso es
idempotente y se reanuda al arrancar desde el estado guardado:

1. **Cierre** (CAS actual `markEndedIfActiveByName`). El que gana el CAS crea la fila `AJUSTANDO`.
2. **Ajuste:** una transacción suma los `elo_adj` sin aplicar de esa temporada por jugador y formato, hace
   `UPDATE format_stats SET elo = GREATEST(<suelo>, elo + delta)` y marca `applied = 1`. Después del cierre no
   entra más ELO (invariante del v1), así que no hay segundo escritor. → `PENDIENTE`.
3. **Archivo** de la clasificación (ya corregida) y congelado de retenidos del v1, como hoy.
4. **Sin pagar.** `distributeSeasonRewards` y `reconcileLastEndedSeasonRewards` no hacen nada mientras el estado
   no sea `APROBADO`; `rewards_distributed` sigue en 0. Los jugadores ven, en vez del aviso de premios:
   «La temporada ha terminado. Los premios se entregan en cuanto el staff confirme la clasificación final.»
5. **Informe del podio** en Discord (lo publica el bot al ver `PENDIENTE`; un avance 48 h antes del cierre): por
   formato, el top 10 con partidas, % de victorias, rivales distintos, % contra su rival más repetido, marcas,
   puntuación máxima y media, alertas, red compartida con algún rival, partidas en las últimas 48 h, ELO corregido.
   Botones: **Excluir jugador…** (lista + motivo), **Quitar exclusión**, **Aprobar y pagar** (pide confirmación).
6. **Aprobar:** `UPDATE podium SET state = 'APROBADO' WHERE state = 'PENDIENTE'` (CAS). Desde ahí no se admiten
   más exclusiones. El mod lo ve en su sondeo y lanza la distribución **por la cola de recuperación que ya existe**
   (la de `season redistribute`); `eligibleTop` salta `retenidos del v1 ∪ podium_excl` y los de debajo suben.
   Sin fallos → `markRewardsDistributed` y `PAGADO`. Con fallos se queda en `APROBADO` y se reintenta (ruta
   actual, idempotente por id de premio).
7. **Aprobación automática:** si pasan `autoApproveHours` sin decisión, el mod aprueba solo (`auto_approved = 1`)
   para que los premios nunca se queden atascados; el bot avisa en el canal al 50 % y al 90 % del plazo.
   `0` = nunca. **El número lo decide Felix.**

Respaldo sin bot: `/rankedadmin podio estado | excluir <jugador> <motivo> | quitar <jugador> | aprobar`.
A los excluidos se les avisa al entrar con el mismo mecanismo del v1 (`retained` + `retainedOnJoin`), texto propio.

Pruebas que cierran la fase:
- JUnit con SQLite: cada transición, caída y reanudación en cada estado, doble aprobación, exclusión tras aprobar
  (rechazada), ajuste aplicado una sola vez aunque se repita, `podium.enabled=false` = comportamiento de hoy
  (los tests actuales de temporada sin tocar).
- **Ensayo completo en el servidor local** (`E:/servidor-local-pruebas`, BD propia; Pruebas no vale porque comparte
  `seasons` con producción): temporada corta, tres jugadores bot, una anulación, cierre, informe, exclusión,
  aprobación, premios en `pending_rewards` y billetes del Buzón con los puestos corridos.
- **Dinero: plan de esta fase y código por Codex hasta «Sin hallazgos» (cierre `xhigh`); tests de dinero de Codex
  intentando cobrar dos veces o cobrar sin aprobación.**
- Tiene que estar viva en Kanto y Kalos **antes del 2027-01-10** (Season 5 cierra el 20-01) o se queda apagada
  para esa temporada.

## 8. Orden, versiones y dependencias

| Fase | Qué | Dónde | Depende de | Novedad para jugadores |
|---|---|---|---|---|
| 0 | Permisos de BD para el bot, canal, lámina de la tarjeta (Codex) | OVH-A, Discord | OK de Felix | no |
| 1 | Telemetría + `/rankedadmin historial` (2.4.0) | mod | — | no |
| 2 | Motor de señales, modo observación | bot | fase 1 con ≥ 7 días de datos | no |
| 3 | Tarjetas, alertas, resumen | bot | fase 2 calibrada, canal | no |
| 4 | Botones y anulación por staff (2.4.x) | bot + mod | fase 3 | no (interno) |
| 5 | Ajuste al cierre + podio retenido (2.5.0) | mod + bot | fase 4 | **sí**: «los premios de temporada se entregan tras la revisión del staff» (con OK de Felix) |

Cada versión del mod: Pruebas primero, Codex contra lo vivo, Kanto y Kalos juntas en el reinicio diario.
El bot: rama `feat/ranked-control`; su despliegue (reinicio del contenedor) pide OK de Felix y se coordina con
las ramas `feat/tickets*` que otras conversaciones tienen abiertas. Módulo apagado por defecto (`RANKED=0`).

## 9. Riesgos y cómo se cierran

- **Falsos positivos que señalan a jugadores honrados.** Nada castiga solo; calibración con datos reales antes de
  encender menciones; `juego_pasivo` sin peso al principio; cada tarjeta dice por qué puntúa.
- **Canal inundado.** 70-150 tarjetas al día es asumible; menciones limitadas a 4/h; objetivo ≤ 5 alertas/día. Si
  molesta, `tarjetas: solo_sospechosas` en `reglas.json` deja las normales solo en el resumen.
- **Premios atascados si nadie revisa el podio.** Aprobación automática + avisos + comando de respaldo.
- **La telemetría rompe un cierre de partida.** Va después de todo, con tope, sin excepción que suba.
- **Pruebas comparte la BD.** Todo por scope, como el v1; el bot publica `pruebas` en otro canal; el ensayo de
  temporada se hace en local.
- **El bot escribe en la BD de ranked.** Permisos mínimos por tabla; la aprobación es un CAS; pagar sigue siendo
  solo cosa del mod en los servidores de pago.
- **`battle.battleLog` no trae lo esperado.** Se comprueba lo primero (§3.2) y hay plan B.
- **Tamaño.** `match` ≈ 9 000 filas por temporada; `match_log` ≈ 5 KB × 9 000 ≈ 45 MB por temporada, purgado.
- **Ramas del bot en curso.** Módulo en carpeta propia, sin tocar `tickets/`; se integra cuando esas ramas estén
  en producción o sobre el commit vivo, lo que llegue antes.

## 10. Fuera de este plan

- Castigos automáticos nuevos, baneos o retirada de dinero ya cobrado.
- Revisar Season 4 con estas señales: no hay datos (el veredicto del ticket #0072 lo da Felix con lo que hay).
- Decaimiento por inactividad y mínimos de partidas para premio (pendientes de Season 5, decisión aparte).
- MongoDB/SQLite como almacenamiento real (igual que el v1: solo MariaDB; SQLite solo en tests).

## 11. Decisiones que necesita Felix

1. OK al plan (o cambios).
2. Pago de temporada retenido hasta el visto bueno: ¿con aprobación automática a las 72 h, otro plazo, o nunca?
3. Quién puede Anular y aprobar el podio: ¿solo Directores y Owner (propuesta) o también Profesores?
4. Veredicto del ticket #0072.
