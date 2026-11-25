# Plan · Anti win-trade v2 + canal de staff `#ranked-control`

Estado: **v3 del plan, corregida tras las revisiones 1 (25 hallazgos) y 2 (18) de Codex, todos resueltos aquí**
(2026-11-24). Nada construido. Pendiente: OK de Felix. El código de las fases 4 y 5 tendrá sus propias rondas de
Codex hasta «Sin hallazgos» (cierre `xhigh`).
Origen: ticket #0072 (el 2.º de Season 4 SINGLES acusa de wintrade al 1.º). El diagnóstico no encontró pruebas
porque `battle_records` no guarda turnos, duración, ELO antes/después ni quién se rindió. Felix pidió «Plan completo».

Principio que no cambia: **nada castiga solo**. El v1 (2.2.40, vivo) sigue anulando en automático solo sus dos casos
objetivos (4.ª partida de la pareja en 24 h, misma IP). Todo lo nuevo de este plan **mide, puntúa y avisa**; quien
decide es el staff, y cada decisión queda registrada con nombre.

## 0. Hechos comprobados (24-11, código de `feat/tienda3` 2.3.35 y BD viva)

- `MatchResult` ya lleva `battleLog`, `turnCount`, `hpRemaining` y `faintedCounts`, pero solo los rellenan
  `CobblemonEventListener` (victoria, huida) y parte de `TurnTimerService`; y **victoria y huida llenan
  `faintedCounts` con sentidos opuestos** (`CobblemonEventListener.kt:146` y `:209`). Una desconexión en `Starting`
  cierra sin batalla creada (`BattleCoordinator.kt:362`, `:401`). Nada de esto se guarda en BD.
- `EndHandler.handle`: el v1 decide en su propia transacción (bloqueo compartido de la fila de temporada,
  `WinTradeGuard.kt:498`) y **termina antes del ELO**. Después `EndHandler` pregunta a la BD si la temporada sigue
  abierta (`:113`) y guarda ganador y perdedor **en dos escrituras separadas sin transacción** (`:203`, `:211`,
  `updateStats` = `playerStatsRepo.save` + `formatStatsRepo.save` con valores absolutos). Entre la pregunta y las
  escrituras el cierre de temporada puede entrar: hoy existe una ventana pequeña de «ELO tardío» y de guardado a
  medias (uno de los dos jugadores). El v1 además puede abandonar su evaluación sin guardar fila y pagar
  (`WinTradeGuard.kt:393`), así que **una partida puntuada puede no tener fila en `wt_log`**.
- `EndReason`: BATTLE_END, FORFEIT, TIMEOUT, DISCONNECT, DEATH, ADMIN_CANCEL, DRAW.
- v1: tablas `wt_<scope>_log|pair|retained|snapshot|snapshot_done` (scope `red` en Kanto/Kalos, `pruebas` en
  Pruebas, que **comparte la BD `cobbleranked`**, incluidas `seasons` y `format_stats`). Un re-proceso de la misma
  partida lee de `wt_log` su veredicto guardado como veredicto de juego (`WinTradeGuard.kt:512`, `:528`).
- Cierre de temporada: **tres caminos** con el mismo CAS `markEndedIfActiveByName`: arranque con temporada distinta
  (`SeasonManager.kt:130`), rotación (`:398`) y `endCurrentSeason` (`:636`). Rutas que emiten premios de temporada:
  `distributeSeasonRewards` (`:824`, devuelve fallos; 0 fallos = `markRewardsDistributed`), `…Quietly` (`:490`),
  el comando `redistributeSeasonRewards` (`:694`) y `reconcileLastEndedSeasonRewards` (`:759`, solo mira
  `findLastEnded`). Todas recalculan con `eligibleTop` (`:454`), que vuelve a leer `format_stats` y los mínimos de
  `rewards.yaml`, y `RewardManager` vuelve a resolver el tramo desde la config (`RewardManager.kt:229`) y conserva el
  primer premio que encuentre por jugador/formato/temporada (`:248`). `startSeason` arrastra las estadísticas de la
  temporada anterior leyendo `format_stats` (`carryOverStats`, `:589`).
- `battle_records` (una fila por jugador y partida: temporada, formato, `timestamp`, `is_winner`, `player_uuid`,
  `opponent_uuid`) se escribe solo en la rama puntuada y fuera de formatos aleatorios, sin empates, sin ámbito
  (Pruebas se mezcla con la red porque comparte nombre de temporada), sin `match_id` y con la hora posterior al fin
  de la partida. **No sirve como fuente de las señales**; solo como base de «rivales distintos» de los mínimos de
  premio, que es lo que ya usa hoy la elegibilidad.
- Otros escritores de `format_stats`: el decaimiento por inactividad (`runEloDecay`, `SeasonManager.kt:1032`) lee la
  temporada en memoria y escribe sin comprobar la BD. Pruebas también escribe en `format_stats` compartida.
- `addSeasonReward` resuelve `pickOne` (sorteo) al encolar y guarda el resultado; tras el `INSERT` en
  `pending_rewards` el billete del Buzón se tramita en segundo plano (`BilletePremio.trasEncolar`) y al arrancar se
  concilian los que faltan (`conciliarAlArrancar`).
- Volumen real: 70-150 partidas ranked al día (pico 154 el 22-11). `wt_red_log`: 211 filas en 2,5 días, 2 anuladas.
- Season 5: 2026-11-22 → **2027-01-20**.
- Bot «Alertas SC» (`E:/PROYECTOS-MC/SCAvisosPrivados`, Node 20, discord.js 14, Docker en Hetzner): pool MariaDB
  (`scpd_bot`, esquema `sctickets`), botones `tk:<acción>:<id>`, `esStaff(member)`, freno (`tickets/freno.js`),
  tests `node --test`. Dos ramas de otras conversaciones sin desplegar (`feat/tickets-auto`, `feat/tickets`).
  Reiniciarlo pide OK de Felix.
- `sclogin.conexion(uuid, ip, red, ts)`: `red` = IPv4 completa o /64 de IPv6.
- SCShowdownNode escribe el protocolo crudo de cada PvP en `logs/scshowdown-combates/<fecha>.log` en cada región.
- Servidor local de pruebas con dos instancias A/B (`E:/servidor-local-pruebas`, candado `candado-ab.ps1`) y BD
  propia: es donde se ensaya todo lo que toca el cierre de temporada (Pruebas comparte `seasons` con producción).

## 1. Arquitectura

```
CobbleRanked (mod, Kanto/Kalos/Pruebas)            Bot Alertas SC (Hetzner)                Discord
  al puntuar: ELO de los dos + wt_rated  (1 tx)
  al acabar: cola acotada → wt_<scope>_match ───►  lee filas sin puntuar (anti-join)
                                                    └─ INSERT wt_<scope>_score ───────────► tarjeta / alerta / resumen
  autoridad, cada 30 s:                             botones del staff ◄────────────────────── Revisar · Limpio · Anular
  └─ aplica wt_<scope>_review pendientes ◄────────  INSERT wt_<scope>_review (única escritura del bot con efecto)
  cierre de temporada (una sola función):
  └─ CAS + estado → ajuste → clasificación final materializada (wt_final) → [espera visto bueno] → pago desde wt_final
```

Decisiones de diseño y por qué:

1. **El mod apunta hechos y aplica decisiones; el análisis vive en el bot.** Un mod solo entra en producción en el
   reinicio diario; los umbrales habrá que afinarlos muchas veces.
2. **El único contrato mod ↔ bot son tablas de `cobbleranked`.** Sin HTTP ni webhook desde el servidor de juego.
3. **El bot solo inserta.** Puntuaciones en `score` y órdenes en `review` (anular, restaurar, excluir, quitar
   exclusión, aprobar podio). **Nunca hace UPDATE de nada del mod**: todas las transiciones las aplica el mod en la
   autoridad, bajo bloqueo, con la versión esperada que trae la orden. Un bot comprometido puede pedir órdenes
   (quedan registradas con nombre), no crear premios ni tocar ELO.
4. **La partida puntuada deja constancia en la misma transacción que su ELO** (`wt_rated`, §2). Es la única fuente
   de verdad de «qué se aplicó» para anular; la telemetría (`match`) es solo observación y nunca decide nada.
5. **Anular no reescribe el ELO en caliente.** Se apunta en `elo_adj` y se aplica una vez, en el cierre, cuando ya
   no puede entrar más ELO (garantizado por la barrera del punto 4). La clasificación en vivo no cambia al anular;
   la final y los premios sí.
6. **El cierre produce una clasificación final materializada y versionada** (`wt_final`): el informe, el archivo,
   el reparto, `/season verify` y la clasificación publicada salen **de esas mismas filas**. Nada se recalcula desde
   `format_stats` o `rewards.yaml` después de sellarlas.
7. **El modo de cada temporada se fija al empezarla** (fila `wt_<scope>_season_mode`), no en la config del momento
   del cierre: una temporada que empezó con ajuste se cierra con ajuste aunque luego cambie la config o se despliegue
   otra versión.

## 2. Tablas nuevas (BD `cobbleranked`, prefijo `wt_<scope>_`)

Patrón del v1: `ensureSchema` por scope, DDL acotado, `CREATE TABLE IF NOT EXISTS`, índices tolerando «ya existe»,
SQL parametrizado, usuario `sc_juego` (mod).

**`rated`** (fase 4, la escribe `EndHandler` en la transacción del ELO) — `match_id PK`, `season_name`, `format`,
`created_at`, y por jugador (`w_`/`l_`): `uuid`, `elo_before`, `elo_after`, `delta`, `at_floor TINYINT` (el
perdedor no perdió por estar en el suelo efectivo), `counted TINYINT` (la partida sumó a partidas/victorias). Solo
existe si **las dos** escrituras de ELO entraron.

**`match`** (fase 1) — una fila por partida terminada con dos jugadores (ranked, casual y random; también empates
y cierres sin batalla). `seq BIGINT AUTO_INCREMENT UNIQUE` (solo orden aproximado, nunca cursor) ·
`match_id VARCHAR(64) PK` · `battle_id VARCHAR(36) NULL` (id de la `PokemonBattle`, para correlacionar protocolo) ·
`season_started` (temporada del `Match`), `season_v1` (la de la fila del v1, si hay) · `format` · `type` ·
`region` · `started_at` (creación de la batalla; NULL sin batalla), `matched_at` (emparejamiento, 2.4.4), `ended_at` (ms) · `season_end_scheduled` (fin programado vigente al acabar) ·
`turns INT NULL` · `end_reason VARCHAR(16)` (motivo real del cierre: `FORFEIT` = rendición voluntaria, incluida la del botón de Cobblemon, que el juego trata como victoria; `AFK` = derrota automática por inactividad, que el juego guarda como FORFEIT para la penalización de cola; 2.4.11. Desde 2.4.12 también: `DISCONNECT` = salida durante la elección de equipo o líderes (el juego: ADMIN_CANCEL, sin ELO); `BATTLE_GONE` = el combate desapareció del registro con jugadores conectados; `ENGINE_STALL` = el motor se atascó y fallaron los empujones; `RECOVERY_FAIL` = falló la recuperación de una elección rechazada (el juego: TIMEOUT); `KNOCKOUT` = todos los Pokémon de ambos lados debilitados (el juego: TIMEOUT, outcome DRAW); `ADMIN_CANCEL` queda solo para el forceend de staff) · `had_battle TINYINT` · `uuid_a`, `uuid_b` (ordenados, como el v1) ·
`winner_uuid NULL` (NULL en empate o sin ganador) · `outcome` (2.4.2: `WIN`/`DRAW`/`NONE`, el resultado que decidió el cierre, aparte del motivo) · por participante `a_`/`b_`: `alive`, `team_size`, `hp_pct`
(0-100), `team` (JSON corto), `rank` y `elo` al acabar (de la caché de clasificación; NULL si no hay) ·
`top10_elo` del formato al acabar (NULL si no hay) · `voided_v1`, `void_reason_v1` · `a_elo_after`,
`b_elo_after`, `a_delta`, `b_delta` (los valores que `EndHandler` calculó, entregados **después** de confirmar sus
escrituras; NULL si no llegaron) · `log_stats TEXT NULL` · `created_at`. **Desconocido = NULL**, nunca 0.
Índices: `(uuid_a, uuid_b, ended_at)`, `(ended_at)`, `(season_started, format, ended_at)`.

**`writers`** (fase 1) — `server_id PK`, `scope`, `version`, `heartbeat_at`. Cada servidor con el mod (Kanto, Kalos,
Pruebas, cualquier otro que escriba en `format_stats`) la renueva cada minuto. Sirve para saber qué versiones
escriben en la BD antes de activar el ajuste (§7.1).

**`match_log`** — `match_id PK`, `created_at`, `source` (`COBBLEMON` o `SHOWDOWN_NODE`), `log MEDIUMBLOB` (gzip,
tope 256 KB; si pasa se corta por el principio), `truncated`, `sha256` del texto completo (NULL = desconocido: el protocolo pasó de 20 000 entradas y solo se guardó
el final). Se conserva la temporada en curso + 30 días tras su cierre (2.4.2: el cierre es el primer momento en que la
telemetría ve la temporada inactiva en `seasons`, guardado en `wt_<ámbito>_season_closed`); la purga va de 500 en 500,
un lote cada vez que la cola está vacía.

**`score`** (escribe el bot) — PK `(match_id, rules_version)`, `score TINYINT`, `signals TEXT`, `scored_at`.
Repuntuar con reglas nuevas añade filas; no pisa las viejas.

**`review`** (insertan el bot y `/rankedadmin`; aplica el mod) — `id BIGINT AUTO_INCREMENT PK`,
`interaction_id VARCHAR(64) UNIQUE` (id de la interacción de Discord o `mc:<uuid sin guiones>:<ms>`),
`scope_season VARCHAR(64)`, `target` (match_id o uuid), `action VARCHAR(16)` (`ANULAR`, `RESTAURAR`, `EXCLUIR`,
`QUITAR_EXCL`, `APROBAR`, `PUBLICADO` (el bot confirma que publicó una revisión del informe); `REVISAR` y `LIMPIO`
también se registran aquí aunque no cambian nada),
`expected_version INT`, `staff_id VARCHAR(48)`, `staff_name`, `reason VARCHAR(255)`, `created_at`, `applied_at`
(NULL = pendiente), `result VARCHAR(32)` (`OK`, `FUERA_DE_PLAZO`, `VERSION_VIEJA`, `SIN_DATOS`, `SIN_CAMBIO`,
`NO_PERMITIDO`, `ERROR`), `applied_by`. Solo se añaden filas; el mod solo rellena `applied_at/result/applied_by`.

**`staff_void`** — `match_id PK`, `season_name`, `format`, `state` (`ANULADA` / `RESTAURADA`), `version INT`,
`last_review_id`, `updated_at`. **El veredicto del v1 en `wt_log` no se toca nunca.**

**`elo_adj`** — PK `(match_id, uuid)`, `season_name`, `format`, `d_elo INT`, `d_matches INT`, `d_wins INT`,
`applied TINYINT DEFAULT 0`, `created_at`.

**`season_mode`** — `season_name PK`, `adjust TINYINT`, `hold TINYINT` (espera visto bueno), `auto_approve_hours`,
`fixed_at`, `fixed_by_version`, `carried_over TINYINT` (el arrastre desde la temporada anterior está completo).

**`podium`** — `season_name PK`, `state` (`CERRADA` → `AJUSTADA` → `PENDIENTE` → `APROBADA` → `PAGADA`),
`revision INT`, `rules_json` (reglas de elegibilidad y premios congeladas en la primera materialización),
`closed_at`, `adjusted_at`, `materialized_at`, `published_revision`, `published_at` (publicación del informe
confirmada por el bot), `approved_at`, `approved_by`, `auto_approved`, `approved_revision`, `expected_rewards INT`,
`archived_revision`, `paid_at`.

**`podium_excl`** — PK `(season_name, uuid)`, `reason`, `staff_id`, `staff_name`, `created_at`, `removed_at`.

**`final`** — PK `(season_name, revision, format, uuid)`, `sport_rank` (puesto en la clasificación deportiva,
como el archivo de hoy, elegibles o no), `prize_rank` (puesto entre los elegibles; NULL si no lo es), `elo_final`,
`matches`, `wins`, `opponents`, `eligible`, `excluded_by` (`V1`, `STAFF`, `MINIMOS` o NULL), `reward_id`,
`reward_tier`, `reward_json` (contenido congelado del premio, con el sorteo `pickOne` ya resuelto),
`ticket_ok TINYINT` (billete del Buzón confirmado), `notice_ok TINYINT` (aviso de exclusión entregado a la cola).
Alcance: el del archivo configurado (`topPlayersCount` o todos), y como mínimo hasta el último puesto premiado.
La revisión aprobada es la que se paga.

**Permisos de BD** (enumerados, sin comodines, en `SCAvisosPrivados/docs/ranked-grants.sql`; se aplican con
`sudo -u mysql mariadb` **después de cada migración que cree tablas**, para los dos scopes `red` y `pruebas`, y se
prueban conectando con el usuario real del bot): `scpd_bot` → `SELECT` en `wt_<s>_match`, `_match_log`, `_log`,
`_rated`, `_staff_void`, `_podium`, `_podium_excl`, `_final`, `_season_mode`, `format_stats`, `seasons`; `SELECT, INSERT` en `wt_<s>_score` y `wt_<s>_review`; `SELECT (uuid, red, ts)` en `sclogin.conexion`.
Ningún UPDATE ni DELETE. Su estado propio (`rc_envio`, `rc_tarjeta`) va en `sctickets`.

## 3. Fase 1 — El mod apunta cada partida (CobbleRanked 2.4.0)

Sin cambio de comportamiento para el jugador, sin tocar el ELO ni el v1.

### 3.1 Captura aislada del cierre
- **Captura en un punto fijo** (`BattleCoordinator.endMatch`, antes del desmontaje de la batalla): un objeto
  inmutable `MatchSnapshot` con lo mínimo (ids, `battle_id`, tiempos, motivo, turnos, vivos/HP/equipo **leídos de
  los actores**, no de `faintedCounts`, y la referencia al `battleLog`). **Cada campo se lee dentro de su propio
  `runCatching`**: cualquier fallo deja ese campo en NULL y nunca sube una excepción al cierre. Si no hay batalla
  (`Starting`), `had_battle = 0` y los campos de combate en NULL.
- Rango y `top10_elo` salen de la caché de clasificación (sin consultas nuevas en el camino del cierre). El ELO
  después y el delta de cada jugador los entrega `EndHandler` **tras confirmar sus dos escrituras** (una observación
  best effort: si no llegan antes de que la cola procese la fila, quedan en NULL y la tarjeta enseña «ELO: sin
  dato»). Desde la fase 4, la fuente fiable es `rated`.
- **Cola propia acotada** (500 elementos; llena = se descarta la más vieja y se cuenta en el log) con **un hilo
  propio** y **su propia conexión** (pool aparte de tamaño 1, `connectionTimeout` 1 s), nunca una del pool del juego:
  si no hay conexión, la fila se descarta. El análisis del protocolo, el gzip y el `INSERT IGNORE` van ahí, nunca en
  el ejecutor ni el presupuesto de 30 s del cierre de partida. Tope 5 s por escritura.
- Al apagar: 3 s para vaciar; lo que no entre se pierde (telemetría, aceptado).

### 3.2 `log_stats` y protocolo
- **Paso previo obligatorio (antes de escribir el analizador):** capturar en Pruebas registros reales de
  `battle.battleLog` de victoria, rendición, desconexión, dobles con movimiento de área, y comprobar que traen
  `|move|`, `|switch|`, `|-damage|` con actor. Se guardan como fixtures de test.
- Si no los traen (plan B): el mod lee el protocolo de **su propia región** desde SCShowdownNode por `battle_id`
  (mismo servidor, fichero local) en el hilo de la cola y lo escribe en `match_log` con `source = SHOWDOWN_NODE`.
  El bot nunca lee ficheros de las regiones. Si no se puede correlacionar por `battle_id`, no hay plan B y
  `juego_pasivo` queda fuera (se decide con Felix antes de seguir).
- `ShowdownLogStats.kt` (puro, con tests) cuenta **por acción del actor**: cada `|move|` es una acción; sus
  resultados se miran **en todos sus objetivos**: la acción es «sin efecto» solo si ningún objetivo recibió daño,
  estado, cambio de características ni otro efecto (un movimiento de área que daña a uno y al otro le es inmune es
  una acción con efecto). `cant` = acción perdida. Cambios voluntarios aparte de los forzados (`|drag|`, tras
  debilitarse). `dmgDealtPct` = suma del % de vida que las acciones directas del jugador quitaron a cada Pokémon
  rival, dividida entre el tamaño del equipo rival (0-100); el daño residual (veneno, clima) no cuenta. Protocolo
  cortado = `log_stats.parcial = true`, y esa partida queda fuera de `juego_pasivo`.
- **2.4.4 · `log_stats` de la fase 1 es provisional** (riesgo aceptado tras el cierre 2 de Codex: el protocolo de Showdown
  tiene casos sin fin —Instruct, Magic Bounce, Dancer, Future Sight a un aliado, Sleep Talk, bloqueos por objeto, HP
  público redondeado— y cada ronda traía casos nuevos). Antes de dar peso a `juego_pasivo`, la fase 2 **recalcula** esos
  contadores desde `match_log` con un analizador validado en registros reales (HP exacto de la línea `split`, movimientos
  inducidos o reflejados, autoría por objetivo); el `log_stats` guardado por 2.4.x nunca se usa tal cual para esa señal.

### 3.3 Config (`battle.yaml`, bloque `antiWinTrade`)
```yaml
telemetry: { enabled: true, storeLog: true, logKeepDaysAfterSeason: 30, queueSize: 500 }
staffReview: { enabled: false, pollSeconds: 30 }   # fase 4
podium: { hold: false, autoApproveHours: 72 }      # fase 5; el número lo decide Felix
```

### 3.4 Comando
`/rankedadmin historial <jugador> [rival] [n]`: últimas partidas con fecha relativa, formato, resultado, ELO ±,
turnos, duración, motivo, vida restante y puntuación del bot. Solo lectura, fuera del hilo del servidor.

### 3.5 Pruebas que cierran la fase
- JUnit: `ShowdownLogStats` con los fixtures (área con acierto e inmunidad a la vez, residual, cambio forzado,
  protocolo parcial); `MatchSnapshot`
  para cada `EndReason`, empate, cierre sin batalla, huida con equipos de tamaño distinto; SQL de `match` en SQLite
  (insert idempotente).
- **Fallos inyectados** (flag solo de test): excepción en cada lectura del snapshot, BD caída y BD lenta (10 s) en la
  escritura, **con el pool del juego ocupado a la vez** → el ELO, los premios por victoria y el traslado siguen
  exactamente el camino normal, y se mide que el tiempo del pago no cambia.
- `writers` muestra Kanto, Kalos y Pruebas con su versión.
- En Pruebas (scope `pruebas`): partida real → fila con turnos > 0, duración coherente, ELO que cuadra con la
  línea `[Elo]` del log, `match_log` que se descomprime y cuyo `sha256` cuadra.
- 91 tests actuales verdes; arranque sin excepciones del mod.
- Codex contra lo vivo antes de Kanto/Kalos (no toca dinero: ronda + cierre). Kanto y Kalos juntas en el reinicio.

## 4. Fase 2 — Motor de señales en el bot (modo observación)

Módulo `src/ranked/` en SCAvisosPrivados, rama `feat/ranked-control` salida del commit de producción. **No publica
nada**: solo puntúa y guarda en `score`.

### 4.1 Lectura
- **En vivo**, cada 15 s: `SELECT … FROM wt_<s>_match m LEFT JOIN wt_<s>_score s ON s.match_id = m.match_id AND
  s.rules_version = ? WHERE s.match_id IS NULL AND m.ended_at BETWEEN <desde> AND now - 10 min ORDER BY m.ended_at
  LIMIT 200`, con `<desde>` = el mayor de (now − 7 días, `rc_estado.ultimo_visto` − 1 h). Sin cursor: una fila
  confirmada tarde por otra región o un hueco de AUTO_INCREMENT no se salta nunca; puntuar dos veces es imposible
  por la PK `(match_id, rules_version)` (`INSERT IGNORE`). Tras una caída de más de 7 días, `ultimo_visto` lleva el
  lector a donde se quedó.
- **Cálculos históricos** (calibración, reglas nuevas, repuntuar): siempre con un intervalo explícito (p. ej. inicio
  de temporada → ahora), nunca con la ventana móvil.

### 4.2 Contexto y denominadores (fijos, para que repuntuar dé lo mismo)
- **Corte de disponibilidad:** una partida se puntúa cuando han pasado 10 min desde su `ended_at` (la cola del mod
  tarda ≤ 5 s), y sus recuentos usan solo filas `match` del **mismo scope** con `ended_at ≤` el de la partida
  (incluida ella) y `created_at ≤ ended_at + 10 min`. Repuntuar más tarde da lo mismo aunque luego lleguen filas
  rezagadas.
- El rango, el ELO y el `top10_elo` vienen de la fila `match`; las últimas 48 h se miden contra
  `season_end_scheduled` de la fila; nunca el estado actual.
- Recuentos de temporada (pareja, concentración, victorias de uno, cuenta alimentadora) **desde `match`** del mismo
  scope y temporada (`season_started`), solo tipo ranked. Empate = partida, no victoria. Las anuladas por el v1 sí
  cuentan (son justo la señal). `battle_records` no se usa (mezcla Pruebas, sin empates ni ámbito).
- Season 5 solo tiene `match` desde que entre 2.4.0: los recuentos de temporada de esas partidas llevan
  `cobertura: parcial (datos desde <fecha>)` y la tarjeta lo dice; desde Season 6, `completa`.

### 4.3 Señales (pesos iniciales en `data/ranked/reglas.json`, recargable sin reiniciar)

| Clave | Qué mira | Puntos iniciales |
|---|---|---|
| `rendicion_rapida` | `end_reason` FORFEIT (nunca AFK) con `turns` ≤ 3 / ≤ 6 | 25 / 15 |
| `rendicion_sano` | `end_reason` FORFEIT (nunca AFK) con vivos del perdedor ≥ los del ganador o `hp_pct` del perdedor ≥ 70 | 25 |
| `juego_pasivo` | el perdedor: ≥ 50 % de acciones sin efecto + cambios voluntarios, y `dmgDealtPct` < 15 | **0** (se mide) |
| `duracion_anomala` | < 60 s, o < 3 s por turno | 10 |
| `pareja_repetida` | 2.ª o 3.ª partida de la pareja en 24 h | 5 / 10 |
| `concentracion` | > 15 % de las partidas de temporada de uno contra el otro (mín. 10) | 15 |
| `victorias_de_uno` | > 25 % de las victorias del ganador contra este rival (mín. 12 victorias) | 15 |
| `red_compartida` | misma `red` en los 30 días anteriores a la partida | 30 |
| `cuenta_alimentadora` | perdedor con < 20 partidas y ≥ 60 % de sus derrotas contra este ganador (mín. 4) | 25 |
| `suelo_elo` | `rated.l_at_floor = 1` (dato del mod, no un delta 0) | 10 |
| `ventana_final` | últimas 48 h según `season_end_scheduled` y alguno top 10 o a < 50 ELO de `top10_elo` | ×1,5 |

Tope 100. **≥ 40 sospechosa**, **≥ 70 alerta** (≥ 50 en `ventana_final`). `juego_pasivo` no suma hasta tener dos
semanas de datos y sus tests de dobles pasados.

### 4.4 Pruebas que cierran la fase
- `node --test`: cada señal (salta / límite que no salta), tope, multiplicador, nulos, cobertura parcial; repuntuar
  la misma partida un día después da la misma puntuación.
- Los dos casos reales de Season 4 del v1 (11-0 en dos días, 8-0 en 1,5 h) dan alerta; 50 partidas normales de
  Season 5, ninguna.
- Lector: dos conexiones MariaDB que confirman en orden inverso (seq 42 antes que 41) y un hueco por rollback → las
  dos filas se puntúan una vez.
- **Calibración:** ≥ 7 días de datos → informe a Felix con la distribución. Objetivo ≤ 5 alertas/día.

## 5. Fase 3 — Canal `#ranked-control`

- **Canal:** creado el 2026-11-24 por el bot (Felix le dio «Gestionar canales»): `「🏆」ranked-control`, id
  `1574950919735611483`, fuera de categoría (el bot no puede crear dentro de [Staff]). @everyone sin ver; Owner,
  Director Pokémon y Profesor Pokémon ven, escriben, adjuntan, reaccionan y leen el historial; el bot además menciona.
  Si se mueve a [Staff], NO sincronizar permisos con la categoría (lo verían todos los del staff). Los roles con
  Administrador lo ven igualmente. Id en `.env` (`RANKED_CANAL`) cuando llegue la fase 3. El scope `pruebas` publica en el canal de
  pruebas de diseño (`RANKED_CANAL_PRUEBAS`), nunca en el real.
- **Tarjeta por partida** (PNG compuesta + embed mínimo): cabezas y nombres, ganador en verde, perdedor en rojo,
  formato, ELO antes → después, turnos, duración, motivo, vida restante, equipos en miniatura. Borde gris; naranja
  + motivos ≥ 40; rojo ≥ 70. Diseño: lámina de Codex con los tres estados; Claude la construye. Sprites: la fuente
  del portal, comprobada por script contra todas las especies/formas de Season 5; sin sprite → nombre.
  Botones solo en sospechosas: `rk:<scope>:<acción>:<match_id>:<versión>` (fase 4).
- **Alerta** con mención a `RANKED_ROL_MENCION` sobre el umbral; sin repetir pareja en 6 h, tope 4 menciones/h.
- **Resumen diario**: partidas, sospechosas, alertas, revisiones pendientes, parejas más repetidas, marcas del v1,
  movimientos del top 10.
- **Envío idempotente** (tarjetas, alertas, resumen e informe del podio): antes de enviar se guarda la intención
  en `rc_envio` con su clave completa (`tarjeta:<scope>:<match_id>:<versión>`, `alerta:…`,
  `resumen:<scope>:<fecha>`, `podio:<scope>:<temporada>:<revisión>`), un **id corto** derivado (sha1 de la clave en
  base32, 25 caracteres, el máximo de Discord para `nonce`), el id del último mensaje del canal antes del intento y
  estado `PENDIENTE`. El mensaje lleva el id corto como `nonce` con `enforce_nonce` y en el pie del embed. Tras
  enviar: `ENVIADO` + id del mensaje. **Reconciliación al arrancar y cada minuto:** cada `PENDIENTE` se busca
  paginando el historial del canal **desde el id guardado antes del intento** (todas las páginas que haga falta;
  el bot tiene «Leer historial» explícito): si está, se guarda su id; si no, se envía. Si no se pudo comprobar
  (sin permiso, error), queda `INCIERTO`: no se reenvía y sale en el resumen diario y en el log.
- **Ritmo:** 1 mensaje/s por el freno existente; error vacío = límite. Atrasos: hasta 200 tarjetas en orden; el resto
  en un mensaje («N partidas sin tarjeta, míralas con `/rankedadmin historial`»).
- **Privacidad:** nunca una IP ni una red; solo «red compartida: sí (N días)».

Pruebas: compositor (medidas, textos largos bajan de letra, equipos de 1 a 6); render de los tres estados enseñado a
Felix; partida real de Pruebas → tarjeta en < 30 s en el canal de pruebas; 300 filas de golpe sin `RateLimitError`;
**caída del bot justo después de que Discord acepte el envío** y justo antes → ni duplicado ni hueco, también con
más de 100 mensajes posteriores y con la ventana del `nonce` ya vencida.

## 6. Fase 4 — Anulación por staff + ajuste al cierre (CobbleRanked 2.4.x, bot)

El ajuste de ELO al cierre va **en la misma versión** que los botones de anular: nunca se acepta una anulación que
el cierre no vaya a aplicar.

### 6.1 Barrera de ELO (`EndHandler`)
- Las escrituras de ELO de una partida puntuada pasan a **una transacción**: `SELECT … FROM seasons WHERE name = ?
  AND is_active = TRUE LOCK IN SHARE MODE` → si no está activa, la partida queda sin ELO (como hoy) → las dos filas
  de `format_stats` y `player_stats` → fila `wt_<scope>_rated` → COMMIT. El CAS de cierre (`UPDATE seasons SET
  is_active = FALSE`) espera a que terminen las transacciones de ELO abiertas, y después de él ninguna escritura de
  ELO puede entrar. Se cierran así el «ELO tardío» y el guardado a medias (o entran los dos jugadores o ninguno).
- En la misma transacción se exige `season_mode.carried_over = 1` de la temporada (si su fila existe): sin el
  arrastre completo no entra ELO (§7.4).
- **El decaimiento por inactividad entra en la misma barrera:** cada escritura suya va en una transacción con el
  bloqueo compartido de la fila de temporada y revalida `is_active` y el nombre dentro; si la temporada cerró, no
  escribe. Así ningún escritor automático cambia `format_stats` después del CAS.
- Los eventos (cambio de tier, premios de tier) se disparan después del COMMIT, como hoy después del guardado.
- Es código delicado (decide ELO y premios): Codex hasta «Sin hallazgos», cierre `xhigh`.

### 6.2 Botones y permisos
- **Revisar:** «en revisión por X» y respuesta privada con historial de la pareja, últimas 10 partidas de cada
  uno, señales y el combate como `.txt`. **Limpio:** «✅ Limpio · X». **Anular:** motivo obligatorio.
  **Restaurar:** tras anular, mientras la temporada siga abierta.
- `rolesRevisan` (Profesores, Directores, Owner) para Revisar/Limpio; `rolesDeciden` para Anular, Restaurar y podio
  (propuesta: Directores y Owner; **lo decide Felix**). El bot comprueba el rol en cada clic y vuelve a comprobarlo
  el mod con la lista de ids permitidos de `battle.yaml` (`staffReview.deciden`), por si el bot está comprometido.
- Cada botón lleva scope, partida y versión vista; la fila `review` hereda `interaction_id` (un doble clic o un
  reintento de Discord es la misma fila).

### 6.3 Qué hace el mod con cada orden (autoridad del scope, cada `pollSeconds`, una transacción por orden, en orden de `id`)
1. Bloqueo compartido de la fila de temporada **activa**; si la temporada de la partida ya no es la activa →
   `FUERA_DE_PLAZO` (después del cierre solo vale «Excluir del podio»). En la misma transacción se lee
   `season_mode` de esa temporada: si no existe o `adjust = 0` → `NO_PERMITIDO` (una anulación que el cierre no
   aplicaría nunca se acepta, venga del botón, del comando o de una orden ya insertada). El comando y el bot hacen la
   misma comprobación al admitir la orden, para avisar en el acto.
2. Fila `rated` de la partida: si no existe → `SIN_DATOS` (la partida no puntuó, o no hay constancia de sus dos
   escrituras); sin marca ni ajuste.
3. `SELECT … FROM staff_void WHERE match_id = ? FOR UPDATE`; si `version ≠ expected_version` → `VERSION_VIEJA`
   (tarjeta vieja, reenvío tardío o dos directores a la vez); el bot refresca la tarjeta.
4. `ANULAR` (estado ausente o `RESTAURADA`): `staff_void` = `ANULADA`, `version + 1`; dos filas `elo_adj` con el
   inverso exacto de `rated` (`d_elo`, `d_matches = -1`, `d_wins = -1` al ganador), con `INSERT … ON DUPLICATE
   KEY UPDATE` para que un ciclo anular → restaurar → anular deje siempre los valores de la última anulación.
   `RESTAURAR` (estado `ANULADA`): `staff_void` = `RESTAURADA`, `version + 1` y **borra** sus filas `elo_adj`
   no aplicadas. Mismo estado pedido = `SIN_CAMBIO`.
5. `applied_at`, `result`, todo en el mismo COMMIT.
- **Marcas:** las anulaciones del staff cuentan como una marca más para cada jugador junto a las del v1 (5 marcas =
  sin premio de temporada). Se leen de `staff_void` (estado `ANULADA`) al congelar la lista de retenidos; `wt_log`
  queda intacto, así que un re-proceso del v1 ve su propio veredicto.
- **Qué deja de contar una partida anulada:** ELO, partidas, victorias y rival distinto (para los mínimos de
  premio). Es decir, a efectos de la clasificación final la partida no existió, salvo como marca. **Rivales
  distintos:** se parte del recuento que ya usa hoy la elegibilidad (partidas puntuadas por pareja en
  `battle_records`, que cubre toda la temporada) y se resta, por pareja, el número de anulaciones del staff de esa
  pareja en la temporada; el rival sigue contando mientras le quede al menos una partida válida (una anulación
  posterior a 2.4.x no borra un enfrentamiento válido anterior).
- **Semántica del ajuste (decisión del plan):** se revierte el delta que se aplicó en esa partida y el suelo se aplica
  una vez al final (`GREATEST(suelo, elo + Σ d_elo)`). No se recalcula el historial entero sin esas partidas (los
  ELO de las partidas posteriores dependen del rating del momento y recalcular todo cambiaría a terceros). El tope
  de pérdida (`maxLossPerMatch`) ya está dentro del delta guardado en `rated`.
- **No se quita lo ya cobrado por victoria** (riesgo aceptado). **Sin aviso al jugador** al anular en esta versión.
- Respaldo sin bot: `/rankedadmin anular <match> <motivo>` y `restaurar <match>`: misma fila `review`.

### 6.4 Ajuste al cierre (siempre que `season_mode.adjust = 1`)
Es la mitad del §7 que no espera a nadie: con `hold = 0`, el cierre ajusta, materializa la final y paga desde ella
sin esperar visto bueno. Ver §7 pasos 1-3 y 6.

Pruebas que cierran la fase: JUnit de la transacción (anular, repetir, restaurar, anular → restaurar → anular,
reenvío tardío con versión vieja, sin fila `rated`, partida ya anulada por el v1, orden con id de interacción
repetido, temporada sin `season_mode` o con `adjust = 0` → `NO_PERMITIDO`, misma pareja con una partida válida
anterior y otra anulada → el rival sigue contando; con solo la anulada → deja de contar; decaimiento que intenta
escribir tras el CAS → no escribe); tests del bot para roles y doble clic; **ensayo MariaDB con las dos instancias locales A/B** (§7.4).
**Codex hasta «Sin hallazgos», cierre `xhigh`.**

## 7. Fase 5 — Cierre único, clasificación final y pago retenido hasta el visto bueno (CobbleRanked 2.5.0)

### 7.1 Modo por temporada
- Al **empezar** cada temporada la autoridad escribe `season_mode` (si no existe) con `adjust` y `hold` de la config
  de ese momento, **solo si el inventario completo de escritores está confirmado**. El inventario es explícito: la
  lista `telemetry.writers-esperados` de la config (se añade en 2.5.0; hoy `kanto`, `kalos`, `pruebasmods`) **más cualquier otra fila
  presente en `writers`**, viva o no. Cada uno debe tener latido de menos de 10 min **y** una versión con la barrera
  del §6.1. Un escritor esperado sin fila, con latido viejo o con versión sin barrera = **inventario no confirmado**:
  la temporada queda con `adjust = 0` y se avisa en el log (nombrando cuáles faltan). Un latido viejo nunca se ignora
  (puede ser un escritor activo cuyo latido falla) y un latido reciente solo vale para la versión que lo escribió:
  el binario que arranca escribe su versión en el primer latido, antes de admitir escrituras de partidas. Para Season 5, que ya empezó, la fila se crea con el comando
  `/rankedadmin podio activar`, que hace la misma comprobación.
- **Desde la activación no se vuelve atrás:** ningún servidor que escriba en la BD (Pruebas incluido) vuelve por
  debajo de 2.4.x mientras exista una temporada con `adjust = 1` activa o en `CERRADA…APROBADA`. Queda escrito en
  `CLAUDE.md` del proyecto y en el skill `desplegar`, y el mod lo comprueba al arrancar: una versión con la barrera
  que ve en `writers` a otro escritor sin ella lo grita en el log y en el canal de staff.
- **Valla para binarios viejos al pagar:** al cerrar una temporada con `adjust = 1`, en la misma transacción del CAS
  se pone `seasons.rewards_distributed = 1`. Una versión anterior que arranque ve la temporada como liquidada y no
  paga por su cuenta; para las temporadas v2 la verdad es `podium.state`.

### 7.2 Una sola función de cierre
Los tres caminos (arranque con temporada distinta, rotación, `endCurrentSeason`) llaman a `SeasonClose.close(name)`.
Con `adjust = 0` hace exactamente lo de hoy. Con `adjust = 1`, máquina de estados en `wt_<scope>_podium`, solo en la
autoridad de pago, cada paso idempotente y reanudable desde el estado guardado:

1. **CERRADA:** una transacción hace el CAS `markEndedIfActiveByName`, la valla `rewards_distributed = 1` y crea la
   fila `podium` en `CERRADA`. O entra todo o nada: no existe temporada cerrada sin fila que reanudar.
2. **AJUSTADA:** una transacción aplica los `elo_adj` sin aplicar (ELO, partidas, victorias) y los marca
   `applied = 1`. Por la barrera del §6.1 ya no puede entrar ELO.
3. **Materializar:** la primera vez guarda en `podium.rules_json` las reglas de elegibilidad (mínimos) y la sección
   de premios de temporada de `rewards.yaml` de ese momento; **todas las revisiones usan esas reglas congeladas**,
   aunque luego se recargue la config. Congela la lista de retenidos del v1 (+ marcas staff), calcula la
   clasificación final sobre los datos ajustados (rivales distintos según §6.3), aplica `podium_excl` y escribe
   `final` con `sport_rank` (alcance del archivo configurado) y `prize_rank` hasta el último puesto premiado (los que
   suben por retenidos o exclusiones incluidos), con `reward_id`, tramo y contenido congelados (el sorteo `pickOne`
   se resuelve aquí, una vez), y `expected_rewards`. En una revisión nueva, un jugador que conserva su `prize_rank`
   **conserva su premio resuelto** (mismo sorteo); solo los puestos que cambian o se incorporan se resuelven, con
   las reglas congeladas. El archivo de la clasificación (fichero y caché) usa `sport_rank` de la revisión aprobada
   y se puede regenerar; informe y reparto usan `prize_rank`.
   - Con `hold = 1` → `PENDIENTE`.
   - Con `hold = 0`: **la misma transacción** que escribe `final` revisión 1 pone `APROBADA`, `approved_revision = 1`
     y `auto_approved = 1`. No existe un estado «materializada sin aprobar» con `hold = 0`: tras una caída se
     reanuda desde `AJUSTADA` (rematerializa) o desde `APROBADA` (paga), y todas las rutas leen `approved_revision`.
4. **PENDIENTE (solo `hold = 1`):** los jugadores ven «La temporada ha terminado. Los premios se entregan en cuanto el
   staff confirme la clasificación final.» El bot publica el **informe del podio** desde `final` (revisión actual):
   por formato, todos los puestos con premio (no solo el top 10), con partidas, % de victorias, rivales distintos,
   % contra el rival más repetido, marcas, puntuación máxima y media, alertas, red compartida, partidas de las
   últimas 48 h y ELO corregido. Botones: Excluir…, Quitar exclusión, Aprobar y pagar. Un avance del informe sale
   48 h antes del cierre (informativo, sin botones).
5. **Órdenes sobre el podio** (`EXCLUIR`, `QUITAR_EXCL`, `APROBAR` en `review`, y la aprobación automática), todas
   en el mod, todas con `SELECT … FROM podium WHERE season_name = ? FOR UPDATE`:
   - `EXCLUIR` / `QUITAR_EXCL`: solo en `PENDIENTE` y con `expected_version = revision`; cambian `podium_excl`,
     recalculan `final` como revisión + 1 y suben `revision`. El bot publica el informe nuevo (y deshabilita los
     botones del viejo).
   - `APROBAR`: solo si `state = PENDIENTE` y `expected_version = revision` → `APROBADA`, `approved_revision`.
     Una exclusión que llega después ve `APROBADA` y queda `FUERA_DE_PLAZO`; una aprobación sobre un informe que
     ya cambió queda `VERSION_VIEJA`. Lo aprobado es exactamente lo que se vio.
   - **Publicación confirmada:** cuando el bot ha publicado el informe de una revisión (envío `ENVIADO`, §5),
     inserta una orden `PUBLICADO` con esa revisión; el mod pone `published_revision` y `published_at` (solo si la
     revisión sigue siendo la vigente).
   - Aprobación automática: el plazo `auto_approve_hours` **cuenta desde `published_at` de la revisión vigente**,
     no desde el cierre: el staff siempre tiene el plazo entero con el informe delante. Los avisos del bot al 50 % y
     al 90 % usan la misma fecha. Para que los premios nunca se queden atascados si el bot no publica nunca, hay un
     tope fijo: a los **7 días del cierre** se aprueba la revisión vigente aunque no se haya publicado (se registra
     así en `podium` y en el log). `auto_approve_hours = 0` = nunca automática (ni el tope). El comando de
     aprobación manual sigue disponible siempre.
6. **Pago (desde `APROBADA`, sea cual sea `hold`):** recorre las filas de `final` de `approved_revision` con premio
   y llama a `addSeasonReward` con el `reward_id`, puesto y contenido **congelados** (no se vuelve a leer
   `rewards.yaml` ni `format_stats`). Idempotente por `reward_id`, que es único por temporada, formato y jugador
   (índice único en `pending_rewards` para esas temporadas; dos intentos concurrentes no pueden crear dos).
   Para cada premio se comprueba además que la fila de `pending_rewards` tiene el contenido congelado y que su
   **billete del Buzón está confirmado**; lo que falte se repara con la conciliación de billetes, que para las
   temporadas en `APROBADA` corre **en cada sondeo**, no solo al arrancar; al confirmarse se pone `ticket_ok = 1`.
   Después se publican el archivo y la caché desde la revisión aprobada (`archived_revision`) y se encolan los
   avisos a excluidos (texto propio, distinto del de marcas del v1; `notice_ok = 1`).
   **`PAGADA` solo cuando todo está hecho:** filas de premio = `expected_rewards`, todos con `ticket_ok`, archivo
   publicado (`archived_revision = approved_revision`) y avisos encolados. Hasta entonces sigue `APROBADA` y el
   barrido la retoma, así que nada de esto se queda sin dueño.

### 7.3 Una sola puerta para todas las rutas de premios de temporada
`SeasonPayoutGate.estado(season)` → `NORMAL` (temporada sin `season_mode` o `adjust = 0`: la ruta de hoy),
`RETENIDA` (v2 en `CERRADA`, `AJUSTADA` o `PENDIENTE`) o `V2` (v2 en `APROBADA` o `PAGADA`: solo paga la función
del paso 6, con `approved_revision`). `distributeSeasonRewards`,
`…Quietly`, `redistributeSeasonRewards`, `reconcileLastEndedSeasonRewards` y `/season verify` consultan la puerta
primero: con `RETENIDA` devuelven «retenida» (un resultado distinto de «0 fallos», que nunca lleva a
`markRewardsDistributed`); con `V2` delegan en el pago desde `final`, y `verify` cuenta contra `final`.
**Recuperación al arrancar y en cada sondeo:** la autoridad recorre **todas** las filas de `podium` que no estén en
`PAGADA` (no solo la última temporada cerrada) y reanuda cada una desde su estado.

### 7.4 Arrastre a la temporada siguiente
`startSeason` puede abrir la temporada N+1 con el podio de N pendiente, pero:
- **El arrastre (`carryOverStats`) espera a que N esté al menos en `AJUSTADA`** y se hace en **una sola
  transacción** que escribe todas las filas de N+1 y pone `season_mode(N+1).carried_over = 1` (unos miles de filas;
  si cae a mitad, no queda nada y se repite entero al reanudar). La fila `season_mode` de N+1 se crea con
  `carried_over = 0` antes de abrir N+1.
- **Hasta `carried_over = 1` no hay partidas puntuables en N+1** en ninguna región: la cola ranked dice «La nueva
  temporada empieza en unos segundos» (cada región consulta la marca cada 10 s), y aunque una partida llegase a
  acabar, la barrera del §6.1 exige la marca dentro de su transacción y la deja sin ELO. Así nadie juega con una
  base incorrecta ni el arrastre pisa una partida ya jugada.
- Como el cierre ajusta en el mismo proceso justo después del CAS, la espera normal es de segundos; si la autoridad
  cae entre medias, al arrancar reanuda ajuste y arrastre antes de nada.

### 7.5 Respaldo sin bot
`/rankedadmin podio estado | excluir <jugador> <motivo> | quitar <jugador> | aprobar <revisión>`: filas `review`.

### 7.6 Pruebas que cierran la fase
- JUnit con SQLite: cada transición, caída y reanudación en cada estado, doble aprobación, aprobación con revisión
  vieja, exclusión tras aprobar, ajuste aplicado una sola vez, `adjust = 0` = comportamiento de hoy (tests actuales de
  temporada sin tocar), la puerta para cada una de las cinco rutas.
- **Ensayo MariaDB con las dos instancias locales A/B** (BD propia, nunca Pruebas), con pausas inyectables por
  flag de test para fijar el orden exacto: caída tras el CAS; escritura de ELO que llega justo después del CAS
  (debe quedar sin ELO); dos regiones cerrando a la vez; aprobación contra exclusión simultáneas; fallo entre dos
  filas de premio y reanudación; arranque de N+1 antes del ajuste; dos temporadas pendientes a la vez; caída entre
  el último premio y `PAGADA`; caída entre la fila de premio y su billete, y fallo del puente del Buzón con el
  servidor vivo (el billete se repara en el siguiente sondeo); recarga de `rewards.yaml` **antes de una exclusión**
  y entre la aprobación y un reintento (el premio de quien conserva puesto no cambia ni se vuelve a sortear);
  `hold = 0` con caída tras materializar y tras el primer premio; caída a mitad del arrastre e intento de puntuar
  antes de reanudarlo (sin ELO); bot caído más que el plazo de aprobación (no se aprueba hasta publicar o el tope de
  7 días); **arranque de la versión anterior con una temporada v2 pendiente** (no paga) y **escritor de la versión
  anterior pausado justo antes de guardar ELO mientras se cierra una temporada** (la activación lo habría impedido:
  se comprueba que `/rankedadmin podio activar` se niega con ese escritor en `writers`). Por cada premio esperado se
  comprueba destinatario, puesto, tramo y billete del Buzón.
- **Dinero: este plan y el código por Codex hasta «Sin hallazgos» (cierre `xhigh`); tests de dinero de Codex
  intentando cobrar dos veces, cobrar sin aprobación o cobrar con un tramo distinto del aprobado.**

## 8. Orden, versiones y fechas

| Fase | Qué | Dónde | Depende de | Novedad para jugadores |
|---|---|---|---|---|
| 0 | Canal, lámina de la tarjeta (Codex) | Discord | OK de Felix | no |
| 1 | Telemetría + `/rankedadmin historial` (2.4.0) | mod + grants | — | no |
| 2 | Motor de señales, modo observación | bot | fase 1 con ≥ 7 días de datos | no |
| 3 | Tarjetas, alertas, resumen | bot | fase 2 calibrada, canal | no |
| 4 | Barrera de ELO, anulación por staff, ajuste al cierre y final materializada (2.4.x) | mod + bot | fase 3 | no (interno) |
| 5 | Espera del visto bueno del podio (2.5.0, `hold = 1`) | mod + bot | fase 4 | **sí**: «los premios de temporada se entregan tras la revisión del staff» (con OK de Felix) |

- Los grants del bot se aplican después de cada migración que cree tablas (fase 1: `match`, `match_log`, `score`,
  `review`; fase 4: el resto) y se prueban con su usuario.
- **Fechas para Season 5** (cierra el 2027-01-20): la fase 4 tiene que estar viva en Kanto y Kalos **antes del
  2027-01-10**; si no, Season 5 se cierra como hoy (sin `season_mode`) y los botones de anular no se encienden para
  ella. La fase 5 puede llegar después: sin ella, Season 5 se paga sola desde la final materializada.
- Cada versión del mod: Pruebas primero, Codex contra lo vivo, Kanto y Kalos juntas en el reinicio diario.
- El bot: rama `feat/ranked-control`; su despliegue pide OK de Felix y se coordina con las ramas `feat/tickets*`.
  Módulo apagado por defecto (`RANKED=0`).

## 9. Riesgos y cómo se cierran

- **Falsos positivos.** Nada castiga solo; calibración antes de menciones; `juego_pasivo` sin peso al principio.
- **Canal inundado.** Menciones limitadas; objetivo ≤ 5 alertas/día; opción `tarjetas: solo_sospechosas`.
- **Premios atascados si nadie revisa.** Aprobación automática + avisos + comando; recuperación de todas las
  temporadas pendientes.
- **La telemetría rompe un cierre de partida.** Captura campo a campo con `runCatching`, cola y hilo propios.
- **La barrera de ELO añade una transacción al cierre de cada partida.** Mismo patrón del v1 (ya probado con
  70-150 partidas/día); tope de tiempo y, si la BD falla, la partida queda sin ELO como hoy (falla cerrado).
- **Pruebas comparte la BD.** Todo por scope; el podio y el ensayo de cierre solo en local; en Pruebas `adjust` y
  `hold` quedan a 0.
- **Vuelta atrás de versión con una temporada v2 abierta.** Valla `rewards_distributed = 1` + regla escrita.
- **El bot escribe en la BD.** Solo INSERT en `score` y `review`; el mod vuelve a comprobar permisos y versión.
- **Tamaño.** `match` ≈ 9 000 filas por temporada; `match_log` ≈ 45 MB por temporada, purgado.

## 10. Fuera de este plan

- Castigos automáticos nuevos, baneos o retirada de lo ya cobrado.
- Revisar Season 4 con estas señales: no hay datos (el veredicto del ticket #0072 lo da Felix con lo que hay).
- Decaimiento por inactividad y mínimos de partidas para premio (decisión aparte).
- MongoDB/SQLite como almacenamiento real.

## 11. Decisiones de Felix (2026-11-24, ~11:50 hora RD)

- **Plan aprobado** tal cual: se empieza por la fase 1 (2.4.0).
- **Aprobación automática del podio: 72 h desde que el informe sale en Discord**, con tope de 7 días desde el cierre
  (`autoApproveHours: 72`).
- **Anular y aprobar el podio: solo Directores y Owner** (`rolesDeciden`); Revisar/Limpio: Profesores, Directores y
  Owner.
- **Ticket #0072: sin pruebas, se mantiene la clasificación de Season 4.**

Preguntas que se le hicieron:

1. OK al plan (o cambios).
2. Pago de temporada retenido hasta el visto bueno: ¿aprobación automática a las 72 h desde que el informe sale en
   Discord (con tope de 7 días desde el cierre), otro plazo, o nunca?
3. Quién puede Anular y aprobar el podio: ¿solo Directores y Owner (propuesta) o también Profesores?
4. Veredicto del ticket #0072.
