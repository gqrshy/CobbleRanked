# historial · CobbleRanked

## Estado actual
- 2.0.93 en Pruebas (cargada y probada en arranque/parada). En `mods/` de Kanto y Kalos para el reinicio de las 07:30
  del 06-10 (sustituye a la 2.0.92 que estaba preparada; en marcha seguía la 2.0.90 hasta ese reinicio).
- Compila contra Cobblemon 1.8.1 (la versión que corre), no contra 1.7.3.
- Pendiente de decisión de Felix: ver la entrada de 2026-10-06, apartado "Pendiente".

## 2026-10-06 · 2.0.93 · empates en ranked al tardar en cambiar de Pokémon (causa real) + auditoría
**Pedido:** "si tardas en cambiar de Pokémon (tras un K.O. o un cambio), el combate se bugea y acaba en empate".
Se suponía arreglado en 2.0.90; no lo estaba.

**Causa raíz (probada):** cuando vence el reloj del cambio forzado (25 s), TurnTimerService mandaba a Showdown
`default`. En el Showdown de Cobblemon (1.7.3 y 1.8.1, `showdown/sim/side.js:625`) `default` en una petición de
cambio llama a `chooseSwitch()` sin argumento y revienta en `slotText.length` (TypeError). El error se guarda en el
stream y el bucle `for await` de `showdown/index.js` que lleva los mensajes de Showdown al servidor muere sin log.
Desde ahí el combate no avanza: los dos actores con `mustChoose=false, request=null`, el watchdog no puede hacer nada
y a los ~45 s cierra como EMPATE sin ELO.
- Reproducido con node contra los ficheros desplegados (Kanto, Kalos y Pruebas tienen el mismo `side.js`):
  `>p1 default` en un cambio forzado mata el stream; `>p1 switch 2` no.
- Logs: desde septiembre 89 empates por "STALL" (Kanto 10, Kalos 79), todos con ese mismo estado (gate GO, sin
  peticiones). Casos con 6/6 vivos son cambios por U-turn/Volt Switch, que también piden cambio forzado.
- La 2.0.90 atacaba otra cosa: en 1.8.1 `BattleSelectActionsHandler` ya descarta la elección tardía.

**Arreglo:** `SafeAutoChoice`: en peticiones de cambio se manda el Pokémon explícito (como el cliente),
`default` solo en peticiones de ataque. Recuperación de "dead state" devuelve la petición pendiente al jugador en vez
de escribir `default`; los empujones del watchdog nunca mandan `default` a un cambio; el log de STALL incluye la
cola del battle log (la última línea enviada a Showdown) para ver la causa de cualquier cuelgue futuro.
Probado con node: individuales, dobles con 1 y 2 cambios, banquillo corto y Revival Blessing.

**Otros fallos arreglados (auditoría + Codex):**
- Empate real de Showdown (`|tie`, Cobblemon no lo interpreta) se cierra al momento como `DRAW` sin ELO.
- Limpieza del combate y de entidades al terminar se hacía fuera del hilo del servidor; ahora en el hilo principal.
- El combate se registraba ~1-3 s tarde (después de la ceremonia): turno 1, rendiciones y desconexiones en esa
  ventana se perdían. Ahora se registra en el mismo tick en que se crea; si el match ya se cerró, se termina.
- Un `forceend`/desconexión durante selección de equipo podía arrancar un combate sin seguimiento.
- Relojes (turno, partida, ajedrez) se paran al empezar `endMatch`, no 5 s después.
- Reloj de ajedrez: derrota por tiempo aunque el jugador acabara de mover (cierre en cola sin comprobar).
- Re-armar el turno regalaba el incremento del reloj.
- El AFK "N turnos seguidos" nunca saltaba: la autoselección reseteaba la racha.
- Desconexiones llegan en hilos Netty en Arclight: se pasan al hilo principal.
- Parada del servidor con partidas abiertas: los jugadores reaparecían en la arena. Ahora se devuelven sin resultado.
  Quien se desconecta a mitad vuelve a su posición previa al reentrar (hasta 1 h).
- Partidas que terminan con la temporada ya cerrada se puntuaban en "Unknown" (8 filas fantasma de la 2→3). Ahora
  la partida guarda su temporada; si ya no está activa (en memoria o en la BD compartida) no hay ELO.
- **Premios de temporada a gente que no jugó:** el soft-reset copia a todos con 0 partidas y hasta ~1250 ELO;
  aparecían en el top y cobraban. Temporada 2: 110 de 200 premios; Temporada 3: 35; 145 en total, 45 reclamados.
  Ahora top, rango y reparto exigen `matches > 0`. Hoy en el top-100 de la T4 había 47 (singles) y 73 (dobles).
- Placeholders del top fuera de temporada mostraban N/A (o las filas "Unknown"); ahora la última temporada
  terminada, y sus cachés no pueden volver a llenarse con datos de la temporada anterior.
- Re-cola tras timeout del rival decía "vuelves a la cola" aunque fallara; varios `catch {}` mudos ahora loguean.

**Verificado:** build OK contra 1.8.1; arnés node en local y en el servidor (Pruebas); Pruebas arranca con 2.0.93
sin errores de CobbleRanked y para limpio; consultas nuevas comprobadas en la BD. Codex: 3 rondas, sin BLOCKERs.

**Pendiente (decisión de Felix):**
- 100 premios de temporada sin reclamar de jugadores con 0 partidas siguen en `pending_rewards` (¿borrarlos?).
- Arreglo de una línea en `showdown/sim/side.js` (`slotText &&`) en las tres regiones: ficheros de producción.
- Carrera al cerrar temporada entre regiones (ventana de milisegundos): necesita transacciones en la capa de BD.
- Tope diario de ELO es por servidor y en memoria; resets de misiones/hitos corren en cada región.
- Pruebas actúa como autoridad de temporada sobre la BD compartida (repartió la T3): conviene un flag.
- Comprobar en juego (no se puede desde aquí): ver la entrada en el informe a Felix.
