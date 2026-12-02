# historial · CobbleRanked

## 2026-12-02 (hora RD) · 2.4.58: aviso rojo del PokéNav con premios sin cobrar
- Pedido (revisión de avisos del PokéNav): Ranked no encendía ningún punto con premios o hitos pendientes.
- Cambio (rama fix/aviso-premios): `ScMenusPuntos.scmenusPendientes` → `combate/ranked` solo si hay algo cobrable en ese servidor (mismo filtro que el Buzón) y el jugador puede abrirlo; falta su clase en `puntos.clases` de SCMenus.
- Verificado: 251 tests, compila.
- Cierre: queda abierta — despliegue, esta misma conversación.

## 2026-11-30 11:55 (hora RD) · 2.4.54: la cola no junta a dos que ya gastaron sus 3 partidas de 24 h
- **Pedido** (Felix): que el emparejamiento no vuelva a juntar a quienes ya tienen el límite (salía «PARTIDA SIN PREMIOS» y sumaba anuladas).
- **Cambio** (rama fix/pareja-cola: fc04fae, 7590f2f, 94e524c): PairLimit (lista cada 3 s) excluye la pareja en cola local y compartida, ranked y casual; aviso a los 30 s si hay un rival saltado; índice por created_at. La misma IP no se excluye.
- **Verificado:** 251 tests; Pruebas 2.4.54 (reiniciado 11:37 RD, vacío): carga sin avisos de WinTrade/PairLimit e índice idx_pruebas_wt_created creado en la base real. Sin prueba con dos jugadores (la copia local la usa otra conversación).
- **Codex:** cierre 1 SIGUE. Queda H1: en los ~10 min entre el reinicio de Kanto y el de Kalos, la Kalos vieja puede juntar a dos suyos con límite (igual que hoy; el código nuevo no puede impedirlo). Aplazados H3 y H7 (para-despues.md); H8 (test) arreglado.
- **ELO:** analizadas las 5 temporadas (top 1 entre ~1500 y 1660); propuesta de más ELO y umbrales más bajos pendiente de decisión de Felix. Nada cambiado.
- **11:47 RD, decisiones de Felix:** 2.4.54 **ARMADO** en Kanto y KalosFabric (`plan-ranked2454-*`); acepta el H1 de Codex (~10 min entre los dos reinicios).
- **ELO (Felix: las dos cosas, en la temporada 5):** escalera 1000-2200 (Evolución I 1250 … Pseudo Legendario 1540, Variocolor 1600, Origen 2200); K ≤1500 48→60, ≤1700 36→44; hitos 1600→1500 y 1800→1650 (ids sin cambiar), el de 2000 con SCC igual. Motivo: el top de cada temporada queda en 1550-1650.
- Escrito en `config/cobbleranked/elo.yaml` y `rewards.yaml` de Pruebas (recargado, OK), Kanto y KalosFabric (**sin recargar**: entra con el reinicio). Copias `*.antes-elo-20261130`; herramienta `E:/tmp/ranked-pareja/elo.py`.
- **Premios de rango saltados (16 jugadores, 35 premios): Felix decide NO entregarlos.** No usar `/rankedadmin rewards requeue` con ellos. Se cobran los rangos que suban desde ahora; los hitos bajados se pueden reclamar.
- Visto y no tocado: el lore de doubles_1400_elo dice «Singles»; el de doubles_1800_elo dice «1 Llave Evento» y entrega llave_megapiedra.
Cierre: queda abierta — comprobar tras el reinicio del 01-12 (03:30/03:40 RD): 2.4.54 y ELO nuevo en Kanto/Kalos, índice idx_red_wt_created y, si todo va bien, git a main con tag prod-2.4.54; lo hace esta conversación («Corregir emparejamiento en rankeds»), con la comprobación programada a las 03:55 RD (E:/tmp/ranked-pareja/watch-restart.cjs).

## 2026-11-27 20:20 UTC · 2.4.52: Salir en la cuenta atrás, vuelta a cola tras tiempo agotado con la regla de visitantes, posición del desconectado · ARMADO (sustituye a la 2.4.50)
- **Pedido** (Felix «Corrígelo para el reinicio»): arreglar los dos casos que se dejaron para después en la 2.4.50.
- **Cambio** 9a6cc15 (2.4.51): `AbandonoSala.preparada` y `enCuentaAtras` hacen que Salir valga en la cuenta atrás de la arena, y el ciclo de vida cancela antes de TeamSelection. La vuelta a cola tras tiempo agotado ahora usa `AbandonoSala.vuelveACola` (visitantes y comprobaciones) y se borra `requeueAfterCancel`. **2.4.52**: `cancelMatch` (mismo servidor) ya no borra la posición guardada de un jugador desconectado; al entrar se le devuelve a su sitio (H8 de Codex). 242 tests.
- **Codex** cierre 2 xhigh CERRADO; H8 arreglado, H9 (texto del aviso cuando el rival se desconecta) aplazado.
- **Pruebas** 2.4.52 desde las 20:17 UTC, carga limpia. **Armado** 20:11 UTC con `plan-ranked2452-{Kanto,KalosFabric}.txt` (2.4.49 → 2.4.52); los planes 2450 y 2451 quedan cancelados. Entra en el reinicio del 28-11: Kanto a las 03:30 y Kalos a las 03:40, hora RD. Sin prueba de dos jugadores: la copia A estaba ocupada. (sustituida a las 20:22 UTC por `plan-ranked2453-*`, de la sesión «Bug en ranked: no sale de cola», que lleva todo esto + el arreglo de «Salir de la cola»; watchers 3401201/3401202 verificados «ARMADO … 1 jars»)
- Prueba con dos jugadores en la copia B con la 2.4.53 (18:00-18:20 RD): no llegó a ejecutarse el paso de Salir en la cuenta atrás (la detección de la sala falló, después expiró el aviso de 17 s y los dos quedaron castigados; el tercer intento no emparejó). Se paró al tercer intento: ese caso queda verificado solo por código, tests, Codex CERRADO y la carga limpia en Pruebas. Copia B devuelta.
Cierre: queda abierta — tras el reinicio comprobar `aplica-ranked2453-*.out` y los logs; publicar sc-menus-cliente 1.21.10; git a main con el tag prod-2.4.53 (conversación «Salir de la sala ranked x3»)
## 2026-11-27 18:35 UTC · 2.4.50 botón «Salir» de la sala x3 + arreglo del buscador · ARMADO (sustituye a la 2.4.49)
- **Pedido** (Felix «Botón Salir con aviso»): salir de la partida en los pasos Confirmar, Equipo y Líder; cuenta como huida (mismo castigo que agotar el chequeo, solo ranked) y el rival vuelve a la cola.
- **Cambio** (32a4e92, 96c2d7a, 58cc426): `AbandonoSala` marca la partida y la cancela por cancelMatch; `cerrada` castiga y devuelve al rival a la cola con las comprobaciones de la entrada del menú (equipo, debilitados, objetos prohibidos; Elo solo en ranked); `sc_rk_salir` dice al cliente cuándo vale Salir; `PASO_MENU` deja pasar el comando por el filtro de arena. Cherry-pick 36899a0 = `aca25f1` (ComandoDeFondo, primer clic del buscador). 242 tests.
- **Codex**: r1 7 hallazgos arreglados; cierre 1 xhigh sobre 8d5b754..58cc426 CERRADO, 2 aplazados (`E:/tmp/ranked-salir/para-despues.md`).
- **Prueba** (copia B, dos jugadores, mod 1.21.10): Salir en el paso 1 y en el 2 → `[AbandonoSala] … left match`, los dos de vuelta, el rival «Vuelves a la cola de Doubles», quien sale «espera 275 s», 0 excepciones. B devuelto.
- **Pruebas** (Hetzner) reiniciada 18:33 UTC con la 2.4.50. **Armado** 18:34 UTC `plan-ranked2450-{Kanto,KalosFabric}.txt` (2.4.49 md5 764351c0… → 2.4.50 md5 2e014fe9…, «ARMADO … 1 jars»). Entra en el reinicio del 28-11: Kanto 03:30 y Kalos 03:40 hora RD.
Cierre: queda abierta — tras el reinicio comprobar `aplica-ranked2450-*.out` y los logs; publicar sc-menus-cliente 1.21.10; git a main con tag prod-2.4.50 (conversación «Salir de la sala ranked x3»)
## 2026-11-27 02:00 UTC · 2.4.49 la sala x3 no se cierra entre listo, equipo y líder · ARMADO (sustituye a la 2.4.48)
- **Pedido** (Felix «Sí, pruébalo ya»): probar en juego una ranked individual con ELO, una de dobles, y que Triples salga como no disponible.
- **Bug hallado en la prueba:** al pasar de un paso al siguiente, `closeHandledScreen()` de la limpieza de listo/equipo cerraba la sala x3 del mod; el paso de líder no se veía y el líder se elegía por tiempo agotado.
- **Arreglo** (3d40b84): `RankedMenu.cerrarPasoGui` no cierra la pantalla si el jugador tiene la sala x3 abierta (`RankedX3.tieneVisita`); el paso de líder sí cierra (sigue el combate). Sin sala x3 todo sigue como antes.
- **Prueba en juego** (copia B, ClaudeTester con la sala x3 contra ClaudeTester3): individual con la sala abierta en los 3 pasos, «3 Líder» visible, combate y ELO aplicado. Dobles: listo, equipo y 2 líderes por bando, «¡Ambos listos! Comenzando batalla», rendición, `[Elo] DOUBLES ganador 1000->1025 (+25)`. La pestaña Triples se niega (formato apagado). 0 excepciones de CobbleRanked. B devuelto (jar 2.2.0 y config originales).
- **Codex** barrido xhigh (`E:/tmp/pokenav-t6/ranked-2449/codex-1`): sin bloqueantes; 2 mejoras sin dinero (la sala enseña unos segundos el paso anterior durante la cuenta atrás o al cancelar), aplazadas a `para-despues.md`.
- **Pruebas** (Hetzner): 2.4.49 (sha256 973aa19b9eea…) desde 01:57 UTC (Done 164 s, «cobbleranked 2.4.49» en la lista de mods), 0 errores de CobbleRanked.
- **Armado** 01:55 UTC: `plan-ranked2448-*` cancelados («CANCELADO … no se cambia nada»), `plan-ranked2449-{Kanto,KalosFabric}.txt` (2.4.45 en vivo → 2.4.49, md5 764351c0…, «ARMADO … 1 jars», copia propia en `ranked2449/<región>/`). Entra en el reinicio del 27-11: Kanto 03:30 y Kalos 03:40 hora RD.
Cierre: queda abierta — tras el reinicio del 27-11 comprobar `aplica-ranked2449-*.out` y los logs de Kanto y Kalos; git a main con tag prod-2.4.49 (esta conversación T6)

## 2026-11-26 20:00 UTC · 2.4.48 PokéNav v3 T6: pantallas de Ranked dibujadas por el mod (x3) · ARMADO (sustituye a la 2.4.47)
- **Pedido** (Felix, T6 «Combatir»): Jugar, la sala de la partida (listo, orden del equipo, líder) y Premios de ranked dibujados por el mod `sc-menus-cliente` 1.17.0 (contrato x3, `RankedX3.kt`); sin mod capaz, todo sigue como antes (FancyMenu o cofres).
- **2.4.48 = rama `feat/t6-laminas` (b3223f1, f1a0f44) + merge de `feat/tienda3` 2.4.46/2.4.47 (lista negra de dobles, entrada de abajo)** en 7717acb. Contiene todo lo de la 2.4.47.
- **Codex:** ranked-x3 (`E:/tmp/pokenav-t6/ranked-x3`) 23 hallazgos, cierre 2 **CERRADO** (H16 bloqueante: el filtro de comandos de la arena rechazaba los clics marcados de la sala y podía castigar por huida; arreglado en `RestrictionService.PASO_MENU`). Pre-producción contra la 2.4.45 en vivo (`E:/tmp/pokenav-t6/ranked-prod`): 9 mejoras de la pantalla de lista negra (código de tienda3), ninguna de dinero ni bloqueante, aplazadas a su `para-despues.md`.
- **Pruebas** (Hetzner): 2.4.48 (sha256 1686dafb15b9…) desde 19:55 UTC, «Version: 2.4.48», telemetría lista, 0 excepciones de CobbleRanked.
- **Armado** 19:56 UTC: `plan-ranked2447-*` cancelados (`.cancelado`, «CANCELADO … no se cambia nada»), `plan-ranked2448-{Kanto,KalosFabric}.txt` (2.4.45 → 2.4.48, md5 8a7655f0…, «ARMADO … 1 jars», copia propia por región en `ranked2448/<región>/`). Entra en el reinicio del 27-11: Kanto 03:30 y Kalos 03:40 hora RD. **La sesión de tienda3 no debe volver a armar la 2.4.47.**
- **Prueba en juego** 22:05-22:24 UTC (copia local B con la 2.4.48 + cliente T6 contra ClaudeTester2 con la pantalla antigua): Jugar con datos vivos; buscar x3 con avisos correctos (falta de 6 Pokémon, «Buscando rival…»); la sala abre al emparejar; paso 1 Confirmar → «¡Ambos jugadores listos!»; paso 2 Equipo → «Equipo confirmado: esperando al rival.»; paso 3 Líder; el combate empieza (6 vs 6, BattleAdapter OK); rendición → fin FORFEIT, anulada por misma IP (correcto), posiciones devueltas; Premios (por rango, temporada, buzón con contador) y Reclamar → «Premio reclamado: Premio prueba». 0 excepciones de CobbleRanked. B devuelto (jar 2.2.0 y config originales). Visto aparte: el aviso «A player disconnected during preparation» sale en inglés (ya existía).
- **27-11 01:55 UTC:** este armado lo sustituye la 2.4.49 (construida encima; entrada de arriba).
Cierre: sigue en la entrada de la 2.4.49 (esta conversación T6)

## 2026-11-26 19:40 UTC · 2.4.46-2.4.47 Lista negra del PokéNav muestra la normativa de dobles · ARMADO
- **Felix:** las normas de dobles se aplican en ranked pero el PokéNav no muestra los nuevos límites y baneos.
- **Causa:** `RankedMenu.negra()` enseñaba los restringidos como «Prohibido» y nunca mostraba el cupo de restringidos, las mecánicas apagadas (mega/Z/dinamax/tera), la cláusula de objetos ni los consumibles reales.
- **Arreglo:** tarjeta «Restringidos por equipo / Máximo N» + restringidos «Restringido» (lo prohibido gana a lo restringido); cláusula de objetos (1..5) y una tarjeta por mecánica apagada; consumibles = ids reales con `BannedInventory.expandToItemIds`, como la cola. Títulos según haya límites.
- **Codex:** r1 7 mejoras (H1-H7, 6 arregladas), cierre 1 **CERRADO** (`E:/tmp/ranked-negra/codex-c1`); H3, H8-H10 (formas, dispositivos Z/Dinamax en mochila o equipados) en `E:/tmp/ranked-negra/para-despues.md`.
- **Verificado:** build + tests; Pruebas con 2.4.47 (Done 19:33 UTC, sin errores de CobbleRanked); en el cliente de pruebas se abre `sc_ranked_lista_negra` y llegan los objetos nuevos (bundle, polvo brillo, cinta focus, roca del rey, pociones, zumo de baya), pero la captura no sacó la pantalla (el cliente tiene el menú antiguo).
- **Armado** 19:37 UTC: `plan-ranked2447-{Kanto,KalosFabric}.txt` (2.4.45 → 2.4.47, «ARMADO … 1 jars»). Entra en el reinicio del 27-11: Kanto 03:30 y Kalos 03:40 hora RD.
- **26-11 19:56 UTC (conversación T6):** este armado lo sustituye la 2.4.48, que lleva todo lo de la 2.4.47 (entrada de arriba); `plan-ranked2447-*` cancelados.
Cierre: queda abierta — tras el reinicio del 27-11 comprobar `aplica-ranked2448-*.out` (la 2.4.48 la lleva dentro) y `mc-logs.sh kanto|kalos grep cobbleranked`, y ver la pantalla en juego (esta conversación)

## 2026-11-25 13:50 RD · #ranked-control: tarjetas + motor de señales (fases 3 y 2 del plan v2) · EN PRODUCCIÓN
- **Pedido** (Felix 25-11, entrada de abajo de las 05:30 UTC): tarjetas por partida ya y motor de señales sin esperar
  7 días. Hecho en el bot Alertas SC (`E:/PROYECTOS-MC/SCAvisosPrivados`, rama `feat/ranked-control` `25b85ee`); detalle
  en su `historial.md`. El bot solo lee la telemetría y añade puntuaciones: nunca toca ELO ni premios.
- **BD:** `GRANT SELECT, INSERT` en `wt_red_score` y `wt_pruebas_score` a scpd_bot (el fichero de permisos vive ahora en
  `SCAvisosPrivados/docs/ranked-grants.sql`); tablas de estado `rc_*` en sctickets.
- **Verificado en vivo:** las 24 partidas de hoy puntuadas (máx. 10, pareja repetida; ninguna sospechosa), 21 tarjetas
  en #ranked-control sin duplicados. Umbrales provisionales 40/70/50 hasta tener 7 días de datos (~02-12), luego se
  recalibran solos y las alertas mencionan a Director Pokémon, Profesor Pokémon y Admin (decisión de Felix).
- Fases 4-5 (barrera de ELO, anulación por staff, ajuste al cierre) no son parte de esto.
Cierre: cerrada

## 2026-11-25 17:30 UTC · 2.4.27-2.4.45 objetos y premios sin pérdidas + PvP: cierre 27 «Sin hallazgos», ARMADO
- **Pedido** (relevo de la entrada de abajo): CobbleRanked nunca destruye ni pierde objetos (H170/H173/H174/H176) y cierre con Codex del PvP en ranked.
- **Hecho:** descartes rechazados donde nacen (Q, Ctrl+Q, creativo, clic de equipo); sobrantes de premios al Buzón (filas `sobra_`, nota en disco antes de insertar); premios de partida reservados antes de escribir el ELO y pagados al final o al Buzón; cobros de misión/hito/Buzón con reserva + prueba `entrega_fichas` en la misma transacción (2.4.37), sin cobro sin reserva (2.4.38); creativo durante el bloqueo: solo se aplica lo que no quita nada, resincronización solo de ranuras (nunca el cursor) + ping/pong (2.4.39-2.4.43, `InventarioSync`); pila del cursor rechazada → inventario, mano secundaria, Buzón, y si no cabe en una fila, fichero `config/cobbleranked/pilas-grandes/` (2.4.45, la devuelve el staff a mano); limpieza solo de clones del combate; `cancelMatch` cierra la batalla huérfana (2.4.35).
- **Codex:** cierres 15-27 (`E:/tmp/ranked-wt-fase1/codex-pvp24NN`), H178 y H218-H227 arreglados; **cierre 27 CERRADO «Sin hallazgos»** (2.4.45, 33281c3, diff completo leído). Riesgos aceptados en `E:/tmp/ranked-wt-fase1/aceptados.md` (solo creativo).
- **Verificado:** build + 33 ficheros de tests verdes (los de telemetría Round1/4/16 fallan a veces con el PC cargado y pasan solos; código sin tocar); Pruebas con 2.4.45 (md5 c8c6d0fd…, Done 17:15 UTC, 0 errores de CobbleRanked). Sin prueba en juego del creativo (la guardia de RAM no dejó abrir el cliente).
- **Armado** 17:23 UTC: `plan-ranked2445-{Kanto,KalosFabric}.txt` (2.4.18 → 2.4.45, «ARMADO … 1 jars»). Entra en el reinicio diario: Kanto 03:30 y Kalos 03:40 hora RD (07:30/07:40 UTC) del 26-11.
- **Novedad:** «En ranked nadie puede atacarte ni pierdes objetos» (servidor/cambio, 3 puntos) en vista previa en «diseño-pruebas» (msg 1575201597913309329). **OK de Felix 25-11 17:35 UTC: publicar tras el reinicio.** Felix archivó esta conversación (25-11), así que la tarea programada se canceló. Tras el reinicio, en otra conversación: comprobar `aplica-ranked2445-*.out` y los logs, y solo entonces publicar con los mismos argumentos sin `--muestra`.
- **Pendiente:** tras el reinicio, `mc-logs.sh kanto grep cobbleranked` (y kalos) sin errores, y publicar la novedad. Tarjetas de #ranked-control + motor de señales: conversación «Ranked: tarjetas #ranked-control + motor de señales» (encargo `E:/tmp/relevos/2026-11-25-ranked-control.md`).
Cierre: queda abierta — lo decide Felix (archivó esta conversación): pedir en otra conversación, tras el reinicio del 26-11, comprobar los logs y publicar la novedad; #ranked-control en la conversación «Ranked: tarjetas #ranked-control + motor de señales»

## 2026-11-25 05:30 UTC · 2.4.19-2.4.26 PvP nunca activo en ranked · CERRADA en la entrada de 17:30 UTC
- **Felix:** «podemos hacer algo para que el pvp no esté nunca activo a los jugadores que están en ranked?». Decidido por Claude: CobbleRanked lo bloquea él mismo, sin config (PvpGuard): en cola, ready check, arena, partida registrada o partida entre regiones preparándose (isBusy) nadie le hace daño a un jugador ni él a otro (golpe, flecha, poción, mascota). Trampas sin autor (lava, TNT, dispensadores) fuera de alcance (aceptados.md).
- 2.4.19-2.4.24: PvpGuard + ALLOW_DAMAGE, salida entre regiones con matchId y `published` (el registro de vuelta solo se borra si el viaje no se pidió), muerte y menús limpian la restricción como en 2.4.18. 2.4.25-2.4.26: ItemDropMixin solo bloquea descartes voluntarios y devuelve la pila (antes destruía objetos: preexistente desde la versión inicial), cámara de espectador, purga de salidas vencidas.
- Codex cierres 1-8 (codex-pvp2419..2426): el PvP en sí quedó limpio; siguen abiertos fallos PREEXISTENTES de soltar objetos y entrega de premios (H170, H174, H176 + 2 regresiones de H173 en 2.4.26). El registro pidió escalar a Fable (H147/H173 volvieron 3 veces).
- Verificado: build + 30 ficheros de tests verdes en cada versión; Pruebas corre 2.4.26 sin errores de CobbleRanked (solo el aviso de latido del arranque). Prueba en juego del PvP no concluyente: ClaudeTester no recibe ningún daño en Pruebas (ni out_of_world).
- Producción: Kanto y KalosFabric siguen con 2.4.18 armada (telemetría fase 1); el PvP NO va en este reinicio. Nota para jugadores pendiente del OK de Felix cuando salga.
- **Felix 25-11 (~10:40 hora RD):** quiere ya las tarjetas por partida en `#ranked-control` (adelanta la fase 3 del plan anti-wintrade v2). Y el motor de señales (fase 2) **no espera los 7 días**: se construye ya y se recalibra solo según se acumulan datos (con pocos días, umbrales provisionales y la tarjeta lo dice; a los 7 días se actualiza sola sin intervención). Se hace en una conversación aparte al acabar esta pieza (bot SCAvisosPrivados, rama `feat/ranked-control`; desplegar el bot pide su OK).
Cierre: cerrada — siguió en la entrada «2026-11-25 17:30 UTC» (2.4.45 armada)

## 2026-11-24 23:50 UTC · Ticket #0076 (Iam_Crissssssss, «top 5 dobles Season 4 sin premio») · SOLO CONSULTA
- **Hallazgo:** no es fallo de entrega. En dobles S4 quedó 5.º por ELO (1261) con **12 partidas**; el premio de temporada pide 20 (`seasonRewardMinMatches` por defecto, sin override). Entre los que llegan a 20 el top 5 es 05ecad57, 64ce8588, 09a402a5, 4c29e36c, 2e1213fd, y esos 5 tienen su fila (champion/elite/veteran). Sin fila S4 para él; su buzón vacío es correcto.
- **Revisión general:** las 27 filas S4/S5 sin cobrar de `pending_rewards` están como 27 billetes en `sccoins.buzon_objetos` (24 jugadores, `ref` distintos, sin duplicados aunque Kanto 07:32 y Kalos 12:37 los guardaron los dos), estado 0 = esperan a que el jugador los recoja. Ninguno se ha cobrado aún.
Cierre: cerrada

## 2026-11-24 23:00 UTC · 2.4.9-2.4.18 telemetría: cierres 7 a 17 de Codex, armado · CERRADA 25-11
- **Cierre 7** (H96/H97) → 2.4.9 (d6a8c12): batalla retenida desde su creación (HeldBattles) para cierres en los que Cobblemon ya la quitó; ganador sin perdedor deja de guardarse como victoria.
- **Cierre 8** (H98-H100 + H17) → 2.4.10 (917d22a): batallas retenidas solo con la captura activa, se sueltan tras leerlas, barrido cada minuto y vaciado al parar; el estado Ended y MATCH_ENDED vuelven a recibir el mismo resultado; plan §7.1 con inventario explícito de escritores (H17).
- **Verificado:** 178 JUnit (los tests de tiempos fallaron 2 de 4 pasadas completas con el PC cargado y pasan solos y en la pasada siguiente); Pruebas arrancó 2.4.9 (20:25 UTC, writers `pruebasmods 2.4.9`); cambio a 2.4.10 en marcha.
- Pruebas verificado en 2.4.10 (20:50 UTC, «[Telemetria] lista», writers `pruebasmods 2.4.10`).
- **Cierre 9** (H101-H106) → 2.4.11 (14ceea4): la rendición propia de Cobblemon se guarda como FORFEIT y la derrota por inactividad como AFK (solo en la telemetría; el juego, ELO y castigo de cola no cambian); historial de staff con tiempos exactos; tres tests reforzados para que prueben su camino real. 182 JUnit verdes. Pruebas pasando a 2.4.11.
- **Cierre 10** (H3, H107-H114) → 2.4.12 (6e5e2d8): causa real de cada cierre en la telemetría (AFK, DISCONNECT, BATTLE_GONE, ENGINE_STALL, RECOVERY_FAIL, KNOCKOUT); cada arranque del escritor con sus propios contadores; con la captura apagada no se hace ninguna copia ni reflexión extra. 186 JUnit; Pruebas verificado en 2.4.12 (21:22 UTC).
- **Cierre 11** (H115-H120) → 2.4.13 (d7e4699): al apagar, la telemetría solo cierra la admisión antes de `ServiceLocator.shutdown()` y drena después (antes retrasaba 3 s la cancelación del juego: ELO guardado sin premios); ninguna sentencia SQL tras la parada (escritura, latido, purga); dos tests reforzados. 190 JUnit. Pruebas verificado en 2.4.13 (21:43 UTC, «lista», writers `pruebasmods 2.4.13`); cierre 12 lanzado en `E:/tmp/ranked-wt-fase1/codex-cierre12/`.
- **Cierre 12** (H121-H127) → 2.4.14 (705bce9): una sola compuerta (`GatedSql`) delante de cada sentencia SQL de la telemetría (escritura, latido, esquema, purga, historial); un único plazo de drenaje de 3 s fijado al cerrar la admisión; `stop()` en finally; los equipos guardan la forma («ninetales-alola»). 195 JUnit. Pruebas pasando a 2.4.14; cierre 13 lanzado en `E:/tmp/ranked-wt-fase1/codex-cierre13/`.
- **Cierre 13** (H124, H128-H132) → 2.4.15 (7587085): migración de columnas de equipo a 512; marca de desconexión en la selección. 199 JUnit; Pruebas verificado en 2.4.15 (columnas 512 en vivo).
- **Cierre 14** (H124, H131, H133-H136) → 2.4.16 (27b337e): `CloseAdmission` decide cierre y marca de desconexión en un solo paso; migración por information_schema (sin metadatos del driver); ids de forma distintos («unown-exclamation», «mr-mime»). 205 JUnit; Pruebas verificado en 2.4.16 (22:39 UTC, «lista», sin «esquema pendiente»).
- **Cierre 15** (H21, H124, H131, H137-H141) → 2.4.17 (2827936): el pool de telemetría cierra su propia conexión al vencer una consulta (`queryTimeoutKillsConnection`, comprobado en el bytecode de Connector/J 9.1); servidor propietario guardado tras la parada; región de la fila = la del escritor en marcha; equipos leídos al crear el combate (las megas ya revertidas no se cuelan); el selector avisa si falta un jugador (DISCONNECT); el escritor no procesa nada pasado el plazo; con la captura apagada no se hace trabajo extra. 210 JUnit. Pruebas pasando a 2.4.17; cierre 16 lanzado en `E:/tmp/ranked-wt-fase1/codex-cierre16/`.
- **Cierre 16** (H128, H139, H142-H145) → 2.4.18 (f1d6295): `MatchAbsence` (DISCONNECT también cuando un paso previo al combate abandona porque falta un jugador: pantalla de listo, teletransporte, cuenta atrás, selección, inicio); sesiones de los pools de telemetría con `innodb_lock_wait_timeout=5` y `max_statement_time=8` (comprobado en MariaDB 10.6.23 en vivo), sin keepalive; plazo de vaciado comprobado también antes de comprimir. 213 JUnit.
- **Canal Discord** `「🏆」ranked-control` (id 1574950919735611483) creado por el bot, fuera de categoría: solo Owner, Director Pokémon y Profesor Pokémon (y Administradores); no sincronizar permisos si se mueve a [Staff]. Detalle en el plan §5.
- **Decisiones de Felix:** grant de scpd_bot sobre la columna ip se deja; batalla huérfana de cancelMatch = tarea aparte después de la fase 1; sin partida en Pruebas, se espera al reinicio.
- Pruebas verificado en 2.4.18 (01:04 UTC, «lista», writers `pruebasmods 2.4.18`, pools abren con los límites de sesión sin error).
- **Cierre 17** (codex-cierre17b, el primer intento se atascó): **CERRADO** con el criterio nuevo (sin bloqueantes ni dinero); 4 aplazados en `E:/tmp/ranked-wt-fase1/para-despues.md` (H142 ventana de 5 s antes de la pantalla de listo, H143 espera de bloqueo al apagar, H144/H146 cobertura de tests). H124 marcado «escalar a Fable» si se retoma.
- **Armado** 01:28 UTC: Kanto y KalosFabric `ARMADO` (2.3.35 f487934d → 2.4.18 099826c1, plan `plan-ranked2418-<R>.txt`), config viva con ámbito `red` y serverId kanto/kalos.
- **Tras el reinicio 25-11** (verificado): Kanto «[Telemetria] lista» 07:32 UTC, Kalos 07:42, versión 2.4.18, sin errores (solo los 3 avisos viejos de luckperms.yaml); 11 tablas wt_red_*; wt_red_writers kanto/kalos 2.4.18 con latido al día. Grants de `docs/ranked-grants.sql` aplicados; probado como scpd_bot desde el contenedor sc-avisos-privados: SELECT de match/match_log/score/review/log OK, INSERT/UPDATE/DELETE y writers/pair denegados.
- **Primera fila real** (Kalos, match 1f4eb56b, 13:59 UTC): turns=22, started ≥ matched, outcome=WIN, season_v1 Season 5, ELO después 1025 (+25) / 1000 (0) = la línea [Elo]; match_log 280 KB descomprime y su sha256 coincide. a_elo/rank/top10 NULL: salen solo de la caché del ranking (peek, best effort), fría tras el reinicio y ninguno de los dos está en el top: por diseño. Empate aún no visto en producción (season_v1 NULL cubierto por tests). Comprobador: `E:/tmp/ranked-wt-fase1/verifica-filas.sh`.
Cierre: cerrada

## 2026-11-24 20:00 UTC · Regulación nueva de dobles (Season 5, solo config `season_presets/default.yml`)
- **Pedido:** dobles con la lista de Felix (1 restringido máx., míticos/movimientos/objetos/habilidades fuera, solo mega y tera); individuales sin tocar.
- **Hallazgo:** el preset viejo tenía `restrictedCount: 2` sin `restrictedPokemon` → el límite de restringidos nunca se aplicaba.
- **Hecho:** `E:/tmp/ranked-regulacion/default-nuevo.yml` (md5 `bc63a1e8…`, singles/triples idénticos a producción); `comprueba-nombres.mjs` = TODO OK contra Cobblemon 1.8.4 + GenesisForms sc40 (objetos también en sc39).
- **Pruebas (cliente ClaudeTester):** Mewtwo+Dialga y Kyurem-W+Calyrex-S rechazados (2 restringidos); Dialga-Origin solo = válido; Mew, Keldeo, Autotomize, Acupressure, Baton Pass, Battle Bond, Costar, Supreme Overlord, Quick Claw, Golurkite y Normalium-Z rechazados; Xerneas, Zygarde, Shedinja, Last Respects, Rage Fist, Shadow Tag, Gengarite, Metagrossite y Rusted Shield válidos. Consumibles de la mochila no probados en juego (mecanismo sin cambios).
- **Kanto y KalosFabric:** copia `default.yml.bak-regulacion-20261124` (md5 viejo `f7a5bb11…`) y fichero nuevo puesto, md5 comprobado. Sin `rankedadmin reload`: entra con el reinicio 25-11 07:30/07:40 UTC.
- **Novedad:** «Nuevas normas en Ranked dobles» (servidor/cambio, 6 puntos) en vista previa en «diseño-pruebas» (msg 1574883215427239937). Felix: publicar tras el reinicio. Comando listo: `. E:/tmp/ranked-regulacion/novedad-args.sh; node E:/RESOURCE-MC/herramientas/anade_novedad.js "${ARGS[@]}"`.
- **Pendiente:** tras el reinicio, `mc-logs.sh kanto grep "Loaded preset"` (y kalos) sin errores, y entonces publicar la novedad.
Cierre: queda abierta — esta conversación («Ranked: regulación nueva de dobles»): comprobar el preset tras el reinicio y publicar la novedad cuando Felix diga «publica»

## 2026-11-24 19:50 UTC · 2.4.8 telemetría: cierre 6 de Codex · PAUSADA (Felix cambia de cuenta)
- **Cierre 6** (3): H94/H95 (regresión H50) arreglados en dd1563d: la telemetría solo reutiliza la copia del protocolo que hace su propio cierre; una lista pasada al `endMatch` público no se guarda (se copia el log vivo); `MATCH_ENDED` recibe un `ArrayList` propio hecho fuera del hilo del servidor (como 2.3.35). H48 aceptado (batalla creada tras vencer la espera de 60 s: se cierra en el mismo tick, sin turnos).
- **Verificado:** 170 JUnit; Pruebas arranca 2.4.8 (19:39 UTC, writers `pruebasmods 2.4.8`).
- **Cierre 7** (`xhigh --cierre`) lanzado 19:36 UTC en `E:/tmp/ranked-wt-fase1/codex-cierre7/` (si el cambio de cuenta lo corta, relanzarlo igual con el mismo brief).
- **Relevo:** «Ranked: fase 1 telemetría 2.4.8 (cierre 7, armado)», encargo `E:/tmp/relevos/2026-11-24-ranked-fase1-f.md`. En paralelo «Ranked: regulación nueva de dobles», encargo `E:/tmp/relevos/2026-11-24-ranked-regulacion-dobles.md`.
Cierre: queda abierta — relevo «Ranked: fase 1 telemetría 2.4.8 (cierre 7, armado)», en pausa hasta que Felix diga «sigue»

## 2026-11-24 19:50 UTC · 2.4.8 telemetría: cierre 6 de Codex · EN CURSO (relevo)
- **Cierre 6** (2, familia «propiedad del protocolo»): H94/H95 arreglados en 2.4.8 (dd1563d): solo se reutiliza la copia propia del protocolo; MATCH_ENDED recibe un ArrayList propio (un suscriptor ya no altera lo que se guarda ni rompe la entrega con una lista inmutable).
- **Verificado:** 170 JUnit; Pruebas corre 2.4.8 (md5 d680421c…, writers `pruebasmods 2.4.8`, 19:39 UTC). Ledger 0 abiertos.
- **Cierre 7** (`xhigh --cierre`, b41c418...HEAD) lanzado 19:36 UTC en `E:/tmp/ranked-wt-fase1/codex-cierre7/`.
Cierre: queda abierta — esta conversación (cierre 7, armado de Kanto/Kalos, primeras filas tras el reinicio)

## 2026-11-24 19:30 UTC · 2.4.4-2.4.7 telemetría: cierres 2-5 de Codex · EN CURSO (relevo)
- **Cierre 2** (21): 9 arreglados en 2.4.4 (48792ab: forceend en el hilo del servidor, empate por KO total, cancelación con batalla = had_battle 1, `started_at` = creación de la batalla + columna `matched_at`, una sola copia del protocolo, captura ligada al arranque del escritor, stop(0), temporadas cerradas por nombre, historial con índices por lado). **Los 12 del analizador de Showdown (H54-H65 y familia H40-H46) aceptados:** `log_stats` es provisional, solo lo lee `juego_pasivo` (peso 0) y la fase 2 lo recalcula desde `match_log` (plan §3.2 actualizado).
- **Cierre 3** (7) → 2.4.5 (13bcb95): generación fijada antes de capturar, nada fuera del hilo del servidor al apagar, `MatchResult` sin campo nuevo (draw va por el cierre), migración de filas viejas, `historial <j> *`.
- **Cierre 4** (4) → 2.4.6 (5411753): hora antes que id, relojes parados en la cancelación, `region` 64, migración por lotes. **Cierre 5** (3) → 2.4.7 (4613048): `endMatch(UUID, MatchResult)` con la firma de 2.3.35 (javap) + `closeMatch`, búsquedas de historial canceladas al vencer.
- **Verificado:** 170 JUnit; Pruebas arranca 2.4.4, 2.4.5, 2.4.6 y 2.4.7 (`[Telemetria] lista`, writers `pruebasmods 2.4.7`, `matched_at`, índices `wtm_ua/_ub` usados por EXPLAIN, `region` varchar(64)). Ledger 0 abiertos tras el cierre 5.
- **Incidencia:** el reinicio de Pruebas de 19:16 UTC echó a `ClaudeTester` (cliente de otra sesión). Plantilla nueva `E:/tmp/ranked-wt-fase1/swap-guard-template.sh` aborta si hay jugadores.
- **Cierre 6** (`xhigh --cierre`, 2.4.7) lanzado 19:22 UTC en `E:/tmp/ranked-wt-fase1/codex-cierre6/`.
- ~~**Pendiente para Felix (no bloqueante):** `cancelMatch` deja viva una batalla ya creada (desde 2.3.35; cambio de juego fuera de la fase 1).~~ Hecho en 2.4.35 (8544fa8), entra con 2.4.45.
Traspaso pendiente: Opus/medium por contexto (reserva vacía); encargo listo en `E:/tmp/relevos/2026-11-24-ranked-fase1-f.md`.
Cierre: queda abierta — esta conversación (cierre 6 de Codex, armado de Kanto/Kalos)

## 2026-11-24 17:35 UTC · 2.4.3 telemetría: arreglos del cierre 1 de Codex · EN CURSO
- **Codex cierre 1** (xhigh, `E:/tmp/ranked-wt-fase1/codex-cierre1/`): 17 abiertos (H6, H31, H33-H47; bloqueante H33: la purga con `INSERT … SELECT FROM seasons` podía bloquear la rotación y el v1).
- **Arreglos (8a40778, 2.4.3):** purga en hilo y pool propios, temporadas cerradas leídas con SELECT simple y hora tomada después; copia propia e inmutable del protocolo; la batalla se lee solo tras admitir el cierre (fuera stashFacts); avisos de cola desde el escritor; season_v1 desde la reserva real (EndHandler.bookingOf); contador Showdown: Roar/Ally Switch con efecto, Safeguard/terrenos/boost 0 sin efecto, Eject Button/Emergency Exit forzados, autogolpe de confusión = acción perdida, Damp culpa al [of], Future Sight y Dancer al bando que golpea; grants del bot solo SELECT en fase 1.
- **BD:** quitado el INSERT de scpd_bot en `wt_pruebas_score/_review` (SHOW GRANTS: solo SELECT).
- **H6 aceptado** (`E:/tmp/ranked-wt-fase1/aceptados.md`): el cierre completo no se prueba en JUnit (necesita servidor); guardia de código + primeras filas reales.
- **Verificado:** build + 157 JUnit (TelemetryRound3Test). Pruebas 2.4.2 OK (arranque, writers, migración). Pruebas 2.4.3 (md5 68f8829f…) reiniciada 17:32 UTC.
- **Codex cierre 2** (xhigh) lanzado en `E:/tmp/ranked-wt-fase1/codex-cierre2/`.
Cierre: queda abierta — esta conversación (cierre 2 de Codex, armado de Kanto/Kalos)

## 2026-11-24 17:05 UTC · 2.4.2 telemetría: arreglos de la ronda 2 de Codex · EN CURSO (relevo)
- **Codex r2** (low, `E:/tmp/ranked-wt-fase1/codex-r2/`): 9 abiertos (H5, H6, H8, H19 + regresiones H28-H32). Todos arreglados en f223082 (2.4.2) y marcados en el ledger.
- **Arreglos:** lectura de la batalla en el cierre (`MatchTelemetry.prefetch` justo tras parar relojes; `submit` en finally se une, una sola fila), copia del protocolo del evento por referencia, sha256 NULL si se recortó a 20 000, `outcome` WIN/DRAW/NONE (empate real por reloj = `MatchResult.draw`), retención desde el cierre persistido (`wt_<ámbito>_season_closed`), purga de 500 en 500 solo con la cola vacía, historial admite antes de resolver nombres (caché en el hilo del servidor). Migración en tablas 2.4.1: ADD COLUMN outcome, MODIFY sha256 NULL.
- **Verificado:** build + 144 JUnit (TelemetryRound2Test nuevo). Pruebas 2.4.1: `[Telemetria] lista` + writers `pruebasmods 2.4.1`. Pruebas 2.4.2 (md5 00cdf70d…) reiniciada 16:59 UTC, arranque sin leer aún.
- **Codex cierre 1** (`xhigh --cierre`, b41c418...HEAD) lanzado en `E:/tmp/ranked-wt-fase1/codex-cierre1/`.
Cierre: queda abierta — relevo «Ranked: fase 1 telemetría 2.4.2 (cierre Codex, armado)» (encargo `E:/tmp/relevos/2026-11-24-ranked-fase1-d.md`)

## 2026-11-24 16:45 UTC · 2.4.1 telemetría: arreglos de la ronda 1 de Codex · EN CURSO (relevo)
- **Codex r1** (3 lentes, `E:/tmp/ranked-wt-fase1/`): 27 hallazgos en 12 familias (3 bloqueantes: la victoria normal salía como cierre sin batalla porque Cobblemon ya quitó la batalla del registro; cierre de Hikari síncrono al apagar; historial en el pool del juego). Todos arreglados en ca3439a (2.4.1) y marcados en `hallazgos.jsonl`.
- **Arreglos:** datos de combate leídos juntos en el hilo del servidor (el evento de victoria/huida los entrega; temporizadores = lectura diferida), estado por arranque, pools cerrados en hilo aparte, latido de `writers` independiente de captura y esquema, `telemetry.serverId` (si no, id de la cola ACTIVA: kanto/kalos/pruebasmods), purga por fin de cada temporada cada 6 h, historial con pool lector propio y semáforo, comodín `*`, «sin resultado» ≠ empate, filas de cancelación (had_battle=0), ELO guardado (con suelo), fin de temporada del calendario, contadores de protocolo por fase/posición.
- **Verificado:** build + 137 JUnit (TelemetryRound1Test nuevo). Grants del bot aplicados para Pruebas + seasons/format_stats/conexion/wt_red_log y probados como scpd_bot (SELECT ok, writers/DELETE/UPDATE denegados); los de `wt_red_match/_score/_review` faltan (las tablas nacen con el reinicio de Kanto/Kalos).
- **Pruebas:** 2.4.1 (md5 baf0caa6…) en mods, reinicio 16:39 UTC; otra sesión reinicia Pruebas a Cobblemon 1.8.4 justo después (Kanto/Kalos pasan a 1.8.4 mañana).
- **Codex r2** (low, solo arreglos) lanzada en `E:/tmp/ranked-wt-fase1/codex-r2/`.
Cierre: queda abierta — relevo «Ranked: fase 1 telemetría 2.4.1 (Codex r2, cierre, armado)»

## 2026-11-24 16:30 UTC · 2.4.0 telemetría anti win-trade (fase 1) · EN CURSO (relevo)
- **Hecho:** commit 1582866: `feature/telemetry/` (MatchSnapshot, MatchCapture, MatchTelemetry con cola/hilo/pool propios, TelemetryStore, ShowdownLogStats), enganche en BattleCoordinator/EndHandler, config `antiWinTrade.telemetry`, `/rankedadmin historial`, `docs/ranked-grants.sql`.
- **§3.2 previo:** `battleLog` trae el protocolo completo (líneas STALL de Kanto con `|switch|p1a: <uuid>`); fixtures reales de Kanto (victoria, rendición, dobles con área, triples) en `src/test/resources/showdown/`, recuento a mano = parser. Sin plan B.
- **Verificado:** build + 123 JUnit (91 + 32: parser, snapshot por EndReason, SQL en SQLite, BD caída/lenta 10 s con pool del juego ocupado = cierre O(1)).
- **Pruebas:** 2.4.0 (md5 ae42aacb…) en mods, reinicio 16:14 UTC; falta leer el arranque y ver `wt_pruebas_*` creadas.
- **Codex r1** (lupas concurrencia/despliegue/integración) lanzada en `E:/tmp/ranked-wt-fase1/`.
- **Pendiente:** arranque Pruebas, grants del bot, partida real en Pruebas, Codex hasta «Sin hallazgos» (cierre xhigh), armar Kanto+Kalos.
Cierre: queda abierta — relevo «Ranked: fase 1 telemetría 2.4.0 (Pruebas, Codex, armado)» (encargo `E:/tmp/relevos/2026-11-24-ranked-fase1-b.md`)

## 2026-11-24 15:50 UTC · plan anti win-trade v2 CERRADO y aprobado por Felix · SOLO PLAN
- **Pedido:** cerrar el plan con Codex y pedir a Felix OK y decisiones (relevo de «Ranked: plan anti-wintrade v2 + panel staff»).
- **Codex:** ronda 1 (`E:/tmp/ranked-wt2/codex-plan1`) 25 hallazgos y ronda 2 (`codex-plan2`) 18 (4 regresiones de los
  arreglos), los 43 resueltos en el plan y marcados en `hallazgos.jsonl` (0 abiertos). Cambios de fondo: barrera de ELO
  (las dos escrituras + `wt_rated` en una transacción con bloqueo de la temporada, decaimiento incluido), cierre único
  con estados recuperables, clasificación final materializada y versionada (`wt_final`) con reglas y premios congelados,
  una sola puerta para las 5 rutas de premios, el bot solo inserta órdenes, `staff_void` aparte de `wt_log`, ajuste y
  anulación en la misma versión (2.4.x), activación solo con todos los escritores (Pruebas incluido) en versión nueva,
  arrastre en una transacción y sin partidas puntuables hasta completarlo, telemetría con conexión propia.
- **Felix (~11:50 hora RD):** plan OK; aprobación automática del podio 72 h desde que el informe sale en Discord (tope
  7 días); anular/aprobar solo Directores y Owner; ticket #0072 sin pruebas, se mantiene Season 4.
- **Commits:** f42cdf5 (v2), 8c04e32 (v3), y el de las decisiones. Nada construido ni desplegado.
- **Pendiente:** construir la fase 1 (telemetría 2.4.0) → relevo «Ranked: fase 1 anti-wintrade (telemetría 2.4.0)».
  El código de las fases 4-5 llevará sus rondas de Codex hasta «Sin hallazgos».
Cierre: queda abierta — fase 1 en el relevo «Ranked: fase 1 anti-wintrade (telemetría 2.4.0)» (encargo `E:/tmp/relevos/2026-11-24-ranked-antiwintrade-fase1.md`)

## 2026-11-24 · plan anti win-trade v2 + canal de staff #ranked-control (ticket #0072) · SOLO PLAN
- **Pedido (Felix):** «Plan completo» tras el ticket #0072 (sin pruebas de wintrade: la BD no guarda turnos, duración ni ELO por partida).
- **Hecho:** `docs/PLAN-ANTIWINTRADE-V2.md` (5 fases: datos por partida en `wt_<scope>_match`; motor de señales 0-100 en el bot
  Alertas SC; tarjetas/alertas/resumen en Discord; botones Revisar/Limpio/Anular con registro; ajuste de ELO al cierre y pago de
  temporada retenido hasta el visto bueno). Claves: el mod solo apunta y aplica, el bot analiza y publica (sin webhook);
  anular no toca ELO en caliente, se aplica al cerrar la temporada.
- **Comprobado para el plan:** código 2.3.35, BD viva (70-150 partidas/día, Season 5 hasta 2027-01-20), bot (mysql2, botones), `sclogin.conexion`.
- **Codex:** revisión del plan lanzada 24-11 (carpeta de tarea `E:/tmp/ranked-wt2/`, con `aceptados.md`); resultado sin leer aún.
- **Pendiente:** leer el resultado, corregir el plan (máx. 1 revisión más) y pedir a Felix: OK del plan, plazo de aprobación
  automática del podio, quién puede Anular, veredicto del ticket #0072. Nada construido ni desplegado.
Cierre: queda abierta — relevo «Ranked: cerrar plan anti-wintrade v2 con Codex y OK de Felix» (encargo `E:/tmp/relevos/2026-11-24-ranked-antiwintrade-plan-2.md`)

## 2026-11-24 05:30 UTC · 2.3.26-2.3.35 · cierres 23-34 de Codex → «Sin hallazgos»; ARMADO para el reinicio
- **Arreglado (cierres 23-33):** la relectura del premio de rango solo en `requeue` (fallo = rojo, nunca «0» verde) y
  aviso de premio solo si se encoló; candado de red GET_LOCK quitado; canje de /ranked reintenta una vez dentro de la
  misma emisión; avisos de compra/misión/canje al chat durante cualquier parte de una partida o si la pantalla cambió;
  contador de navegación único (ranked, tienda, misiones) con la marca del clic; cabeza genérica sin nombre;
  conciliación de billetes en su propia corrutina; `season redistribute/verify` y `buzon enviar` en la cola de
  recuperación; al apagar: admisión cerrada lo primero en SERVER_STOPPING, pendientes rechazados con su nombre
  completo, 60 s para el activo; búsqueda de perfiles solo en el hilo del servidor.
- **Aceptado (aceptados.md):** por Felix (24-11 ~00:00 hora RD) toda la familia «navegación de pantallas» y el detalle
  de `buzon enviar seco` limitado a 40; además ventanas de staff entre regiones, comandos heredados (setelo, rotate…),
  recuentos de SeasonManager (sin tocar), comando activo al apagar, por id y no por emisión en /ranked.
- **Verificado:** build + 91 JUnit en cada versión; Pruebas con 2.3.26/31/32/34/35 arranca sin excepciones del mod,
  `normalized at startup: 0`, `buzon enviar "Season 4" seco` = 27; cierre 34 xhigh «Sin hallazgos» sobre ff3fbea...b41c418.
- **Armado:** `plan-ranked2335-{Kanto,KalosFabric}.txt` (2.2.40 `85e63a8d…` → 2.3.35 `f487934d…`, copia por región en
  `_pendiente-reinicio/ranked2335/`), vigilantes «ARMADO … 1 jars» 05:23 UTC. Entra en el reinicio diario (Kanto 07:30,
  KalosFabric 07:40 UTC).
- **Pendiente:** tras el reinicio, comprobar en los logs de las dos regiones la 2.3.35 sin errores, y entonces publicar
  la novedad del Buzón (OK de Felix 24-11) y la 2.3.4 (OK de 23-11); git a main (`git-a-main.sh`); flechas de
  temporadas en el pack (sesión «Pack: flechas de temporadas en Clasificación ranked»); prueba en juego del canje.
- **07:52 UTC:** 2.3.35 viva en Kanto (07:32) y Kalos (07:42): `Services initialized`, `normalized at startup: 0`, sin errores del mod; aplica = HECHO; Pruebas también 2.3.35. Novedades publicadas en el launcher: «Tus premios de ranked sin cobrar llegan al Buzón» y «Vuelve a la elección de equipo en ranked»; tarjeta Discord publicada con OK de Felix en #actualizaciones (msg 1574764099924009071; quedan 2 de otras sesiones para el siguiente lote). git-a-main omitido (origin upstream). Falta probar el cobro dentro del juego.
Cierre: cerrada

## 2026-11-24 ~03:00 UTC · 2.3.20-2.3.25 · cierres 17-22 de Codex arreglados (EN CURSO, relevo)
- **Arreglado:** catálogo de cosméticos sin aparcar hilos IO; `buzon prueba/enviar` comprueban que el Buzón está activo
  (`Buzon.activo` por reflexión); Top: un solo estado para cabecera y cuerpo, temporada pedida conservada si falla la
  lectura, orden por número (prod = Season 1-5, comprobado en BD), flecha de vuelta; Mojang en 2 hilos propios; billete
  = `globe_banner_pattern` (el papel se gastaba en recetas), título con el rango, «Si nunca has cobrado…», «SCC
  vinculados»; avisos de compra al chat si hay paso de partida; reset/resetAll/requeue fuera del hilo, en orden, con
  GET_LOCK de red y recuento real.
- **Aceptado (fuera de alcance):** diario del Buzón en el hilo del servidor (API de CustomCoreSCC) → aceptados.md.
- **Verificado:** build + JUnit OK en cada versión; Pruebas con 2.3.21 arranca sin excepciones del mod,
  `normalized at startup: 0`, `buzon enviar "Season 4" seco` = 27 filas. Vista previa novedad Buzón en diseño-pruebas
  (mensaje 1574582386283388969), sin OK de Felix todavía.
- **Pendiente:** cierre 23 (2.3.25, `E:/tmp/ranked-buzon/codex-cierre23/`) → «Sin hallazgos»; jar final a Pruebas;
  armar Kanto/KalosFabric; OK de Felix a la novedad; publicar la 2.3.4 cuando esté viva.
Cierre: queda abierta — relevo (encargo E:/tmp/relevos/2026-11-24-ranked-buzon-cierre23.md)

## 2026-11-23 · 2.3.4 · /ranked y /ranked menu vuelven a abrir la elección si se cerró
- **Pedido (Felix):** si el menú de elección se cierra a mitad de ranked (Esc, o otra ventana como los resultados del
  Escondite), `/ranked` y `/ranked menu` no lo vuelven a abrir.
- **Causa:** `restrictions.yaml` vivo (Kanto y KalosFabric), perfil `arena`, bloquea `ranked` y `casual`; ese perfil
  rige desde el «listo» hasta el final (READY_CHECK y ARENA). El filtro solo dejaba pasar `/ranked menu listo|equipo|lider …`
  (los botones), así que el comando a secas daba «comando bloqueado». Además, `/ranked` sin FancyMenu (o sin estar en
  `usan-menus.txt`) abría el cofre del hub, sin mirar el paso activo.
- **Arreglo:** `RankedMenu.tienePaso/reabrirPaso`; `RestrictionService` deja pasar `/ranked`, `/ranked menu` y `/casual`
  a secas solo mientras hay paso abierto (en el combate siguen bloqueados); los tres comandos reabren primero el paso
  (listo, equipo o líder) en la forma que use el jugador (pantalla FancyMenu o cofre).
- **Verificado:** build + JUnit OK; Pruebas con 2.3.4. **Pendiente:** prueba en juego con dos jugadores; producción
  sale junto con el lote 2.3.x (premios al Buzón), que sigue en Pruebas.
- **Novedad:** vista previa en diseño-pruebas (mensaje 1574545601998102630, `--tipo servidor --clase arreglo`, «Vuelve
  a la elección de equipo en ranked»). Publicar con `anade_novedad.js` (mismos argumentos sin `--muestra`) solo cuando
  2.3.5 esté viva en Kanto y Kalos. **Felix dio el OK al texto (23-11 ~17:20 hora RD)**: se publica tal cual en
  cuanto 2.3.5 arranque sin errores en las dos regiones, sin volver a preguntar.

## 2026-11-24 00:30 UTC · 2.3.11-2.3.19 · cierres 8-16 de Codex + fallo de dinero vivo de `scdk unavez` (EN CURSO, relevo)
- **Cierres 8-16 arreglados** (commits b8…de78a27): un envío en vuelo por fila con relectura antes de guardar, filtro de
  temporada en repeticiones, huella con longitudes, textos del billete con el descriptor de /ranked (PremioRk,
  secciones «primera vez / repetido»), plazos de red JDBC (socketTimeout 60 s, connectTimeout 10 s, findById 10 s),
  reset/requeue/hitos rechazados fuera de Kanto/Kalos, Top entre temporadas, carga única del catálogo de cosméticos.
- **Fallo de dinero en producción (2.2.40, desde Season 4):** las filas de rango con un solo `scdk unavez` se leían
  partidas por «;» y pagaban también la lista de repetido. 34 cobros: 12×5.000 ₽ de más, Fabideus2004 y DmocXd (S5,
  repetidos) 50.000 ₽ + 3 llaves Evento de más y sin su fragmento. **Felix: dejarlo así.** Arreglo: formato versionado
  (SOH delante) + normalización al arrancar; la única fila pendiente se normalizó a mano en prod (OK de Felix).
- **Aceptados por Felix (23-11):** desconexión/cambio de región o minijuego durante el cobro, fallo del diario del
  Buzón + caída antes del INSERT. Lista completa: `E:/tmp/ranked-buzon/aceptados.md`.
- **Verificado:** JUnit OK (95 tests) en cada versión; Pruebas con 2.3.18 arranca sin excepciones del mod, conecta con
  los plazos nuevos, `normalized at startup: 0`, `buzon enviar "Season 4" seco` muestra las secciones bien.
- **Pendiente:** cierre 17 (2.3.19) en `E:/tmp/ranked-buzon/codex-cierre17/` → «Sin hallazgos»; jar final a Pruebas;
  armar Kanto/KalosFabric (vivo 2.2.40, md5 `85e63a8d…`); vista previa de la novedad del Buzón; publicar la 2.3.4.

## 2026-11-23 · 2.3.0-2.3.10 · premios de ranked al Buzón + ranking de temporadas anteriores (EN CURSO, relevo)
- **Pedido (Felix):** premios de ranked «no entregados»; usar el Buzón de la PokéNav; ver seasons anteriores. **Causa:**
  no se pierden, esperan en `pending_rewards` a que pulsen «Reclamar» (Season 4: 44 cobrados, 26+1 sin cobrar; S3 54, S2 7).
- **Decisiones de Felix:** paquete en el Buzón; solo Season 4 (automático Season ≥ 4); selector de temporadas; confirmar
  entrega = igual que /ranked (sin registro por comando).
- **Hecho (feat/tienda3, commits f00cda4…edba8fc; 2.3.4 = arreglo de menú de otra sesión, incluido):** `BilletePremio.kt`
  (billete = papel con id + created_at + huella de comandos; clic derecho = CAS con dueño/emisión/huella; cola única
  ≤3/tick solo con el dueño desconectado; conciliación al arrancar; marca «a medias»), `BuzonPuente.kt`, cobro solo en
  servidores de pago (scope red) en todas las rutas, premios de rango solo en ellos, `/rankedadmin buzon enviar|prueba`,
  ranking `/ranked menu top <fmt> <pág> [n]` + flechas en `menus-fancymenu/familias/ranked.js` (sin publicar).
- **Verificado:** JUnit OK; Pruebas 2.3.8 arranca sin excepciones del mod; en Pruebas `buzon enviar seco` = 27 filas,
  «servidor de pago: no» y envío real rechazado. Canje en el juego NO probado (servidor local ocupado por otra sesión).
- **Codex:** plan + r1-r2 + cierres xhigh 1-7 arreglados; cierre 8 (2.3.10) en `E:/tmp/ranked-buzon/codex-cierre8/`.
- **Pendiente:** cierre 8 → «Sin hallazgos»; jar final a Pruebas; armar Kanto+Kalos con `aplica_al_reiniciar.sh` (al
  arrancar enviará solos los billetes de Season 4); comprobar log `[Buzon] startup reconcile`; publicar flechas del menú.
## 2026-11-21 07:55 UTC (03:55 hora RD) · GenesisForms sc39 + Builder 2.22 + EvoFix 1.67 + Ranked 2.2.14 LIVE en Kanto y Kalos (ticket #0035)
- **Aplicado** en el reinicio diario: `aplica-Kanto.log` 07:30:12 y `aplica-KalosFabric.log` 07:40:13 = OK sc39 y
  2.2.14; un solo jar de cada uno de los 4 en `mods/`/`plugins/` de las dos regiones.
- **Arranque verificado:** los 4 cargan (Builder v2.22, EvoFix v1.67, genesisforms sc39, cobbleranked 2.2.14), 0
  excepciones de sus paquetes; `[HabilidadMega] BATTLE_ENDED subscribed` en las dos; `[HabilidadForzada]` curó al entrar a
  6 jugadores en Kanto (182 Pokémon) y 5 en Kalos (300) en los primeros minutos. cobbleranked solo da avisos de config
  (claves obsoletas en battle/missions/config.yaml), no errores.
- **git-a-main:** Builder (prod-2.22), EvoFix (prod-1.67), Genesis (prod-1.2.6-1.8.0-sc39) = OK, main y tag en GitHub.
  Ranked = OMITIDO: su origin es el repo original (gqrshy/CobbleRanked), no de Chaktet; no se sube.
- **Pendiente:** YioKM no ha entrado desde el reinicio; sus Sableye con Prankster siguen con AbilityForced en el almacén
  central (se curan en su próxima entrada: comprobarlo entonces). Texto de respuesta al ticket #0035 pasado a Felix.

## 2026-11-21 00:30 UTC · 2.2.25-2.2.40 · anti win-trade cerrado y armado para el 22-11
- **Codex rondas 10-26:** todo lo hallado arreglado (huida anulada = upsert atómico; COMMIT rechazado con rollback
  confirmado = pago normal; límites JDBC en lecturas auxiliares, migración y avisos; conexión descartada si falla el
  rollback; evaluación abandonada cancelada y sin bloqueos; veredicto fuera de los 30 s del EndHandler; cierres antes de
  crear el combate y casual sin temporada = sin marca; aviso de retención solo en el ámbito `red`; Mongo con índice único).
  Ronda 24: Felix cerró el alcance (configuraciones mal puestas y MongoDB/SQLite fuera; 2.2.39 deshace el cambio de la
  ronda 23). **Ronda 26 (00:20 UTC 21-11) = «Sin hallazgos».**
- **Verificado:** JUnit OK en cada build; `rankedadmin wintrade prueba` = AUTOPRUEBA OK en Pruebas de 2.2.24 a 2.2.38
  (2.2.39/2.2.40 no pueden: entre temporadas, Season 5 empieza el 22-11); 2.2.40 arranca en Pruebas sin errores del mod;
  upsert de huidas probado en MariaDB sobre tabla temporal. Config real: Kanto y KalosFabric `group: red` + autoridad,
  Pruebas `pruebas` sin autoridad. Season 4 cerrada y pagada por 2.2.1 (`rewards_distributed=1`).
- **Armado:** vigilantes `arma-tras-reinicio.sh` (OVH-A `_pendiente-reinicio/`, log `arma-tras-reinicio-<región>.log`,
  límite 21-11 10:00 UTC) esperan a que 2.2.14 esté vivo tras el reinicio del 21-11 y entonces lanzan
  `aplica_al_reiniciar.sh` con `plan-ranked2240-<región>.txt` (2.2.14 → `ranked2240/<región>/cobbleranked-2.2.40.jar`,
  md5 `85e63a8d…`) para el reinicio del **22-11** (Kanto 07:30, Kalos 07:40 UTC). Nada reiniciado.
- **Pendiente:** 21-11 ~07:45 UTC comprobar que el log del vigilante dice «ARMADO»; 22-11 tras el reinicio `aplica-<región>.log`
  OK, arranque sin errores, autoprueba en Pruebas ya con Season 5, `git-a-main.sh --tag prod-2.2.40`; novedad
  «Dejarse ganar en ranked ya no sirve» en vista previa (diseño-pruebas, mensaje 1573494081575723020): publicar el 22-11
  tras el reinicio y solo con OK de Felix.

## 2026-11-20 18:30 UTC · 2.2.15-2.2.16 · anti win-trade
- **Pedido (Felix):** limitar el win trade (dejarse ganar para sacar premios), castigando con aviso claro para que no
  haya tickets. Decisiones de Felix: 3 partidas por pareja en 24 h; misma IP nunca cuenta (multicuentas); partida
  anulada = sin ELO ni premios para los dos; aviso en la 3.ª; 5 anuladas en la temporada = sin premio de temporada.
- **Casos reales Season 4:** emigod_980 ganó 11-0 a elmiguelon25 (dobles, 16-17 nov); darkisaak 8-0 a enriquepr0 (25-10,
  1,5 h). El perdedor estaba en el suelo de 1000: perder no le costaba nada. Cada victoria daba 3125 $ (5/día), llave
  (1/día), caramelos y misiones.
- **Hecho:** `feature/battle/WinTradeGuard.kt` (tablas `wintrade_log`, `wintrade_retained` en la BD compartida),
  enganche en `EndHandler` (sin ELO/stats/misiones/comandos de premio, chat + subtítulo), retención en
  `SeasonManager.eligibleTop` (los de debajo suben), aviso al entrar, `/rankedadmin wintrade [jugador|prueba]`.
  2.2.16: también cuenta casual/random (la cola casual paga los mismos comandos de victoria).
- **Codex:** 9 rondas (2.2.15→2.2.24), todo lo encontrado arreglado. Clave: tablas por ámbito `wt_<scope>_*` (prod
  `red`, Pruebas `pruebas`: Pruebas COMPARTE la BD `cobbleranked` con producción), una transacción por partida (bloqueo
  de pareja + bloqueo compartido de la fila de temporada), lista de retenidos congelada al cerrar la temporada, solo la
  autoridad de temporada de `red` paga. Fuera de alcance (acordado): pago solo a jugador conectado dentro de 30 s (diseño previo).
- **Verificado:** 79 tests JUnit; `/rankedadmin wintrade prueba` = «autoprueba OK» en Pruebas en cada versión hasta 2.2.23
  (2.2.24 en Pruebas, autoprueba y ronda 10 de Codex en curso al relevo).
- **Pendiente:** ronda 10 → «Sin hallazgos»; revisión de Codex del diff contra lo vivo; armar para Kanto+Kalos en el
  reinicio del **22-11** (el 21-11 ya lleva 2.2.14); novedad para jugadores (con OK de Felix). Season 4 acaba hoy: aplica a Season 5.

## 2026-11-20 12:00 UTC · 2.2.2-2.2.14 · copias de ranked con la habilidad base (ticket #0035)
- **Pedido (Felix, ticket #0035 YioKM):** 2 Sableye no sacaban Espejo Mágico al megaevolucionar; «de raíz» y quitar el
  bloqueo a todos. **Causa:** habilidades guardadas FORZADAS (tienda del Builder ≤2.01, CustomCrianza ≤1.58, EvoFix ≤1.55)
  que Cobblemon nunca cambia en megas ni evoluciones. Escaneo 20-11: 409.990 forzadas (18.856 jugadores).
- **Arreglo (4 repos, todo en Pruebas):** GenesisForms sc39 (guarda/restaura la habilidad base en cada mega, migra megas
  viejas, cura al entrar/sacar/combate), CustomBuilderCobble 2.22 (cura al entrar por UUID en tandas de 40, compras no
  forzadas salvo formas sin ese hueco, ranura común/oculta en carrito y menús), CustomEvoFix 1.67 (evolución por hueco),
  CobbleRanked 2.2.14 (copias de ranked con la habilidad base, validación en el hilo del servidor).
- **Verificado:** 5 autopruebas OK en Pruebas (`genesis habilidadmegatest|formaforzadatest`, `evofix habilidadtest`,
  `cobblebuilder habilidadforzadatest|carritotest`), CARRITO TESTS OK, Ranked JUnit OK. Codex cierre xhigh: 26 rondas,
  todo lo encontrado arreglado; **ronda 27 (13:41 UTC) = «Sin hallazgos»**.
- **Armado 13:55 UTC para el reinicio diario del 21-11 (Kanto 07:30, Kalos 07:40 UTC; 03:30/03:40 hora RD):** Builder
  2.22 y EvoFix 1.67 con `mc-deploy.sh prod --no-reload`; GenesisForms sc39 y Ranked 2.2.14 con `aplica_al_reiniciar.sh`,
  planes `/home/ubuntu/_pendiente-reinicio/plan-habforz-<región>.txt`, almacén `habforz/<región>/`, salida `habforz-<región>.out`.
  Los 4 jars = md5 de los probados en Pruebas. Nada reiniciado.
- **Tras el reinicio:** `aplica-<región>.log` OK, arranque sin errores de los 4, líneas `[HabilidadForzada]`/`[HabilidadMega]`,
  Sableye de YioKM sin AbilityForced, `git-a-main.sh` de los 4, respuesta al ticket #0035.
- **Siguiente:** E:/tmp/relevos/2026-11-20-habilidades-forzadas.md (briefs y resultados: E:/tmp/habforz/codex-cierre*/).

## 2026-11-16 · 2.2.1 · ranked rota por estar de espectador en otro combate
- **Pedido (Felix, ticket):** AndresJoestar46 (Kalos) miraba el combate de unos amigos mientras esperaba ranked; al
  empezar la suya no podía elegir ataques y perdió 18 de ELO.
- **Causa:** Cobblemon 1.8.3 solo quita a un espectador de `PokemonBattle.spectators` cuando su cliente manda
  `RemoveSpectatorPacket`. Su ranked (16-11 20:53 UTC vs mrossini08, combate 572f715b) le mandó su propio
  `BattleInitializePacket`, pero seguía apuntado como espectador del otro combate, que le siguió mandando paquetes y su fin
  le cerró la pantalla («no estoy viendo mi propio combate»). El temporizador jugó por él (`Forced switch timed out`
  20:57:42), salió y perdió −18 por DISCONNECT (match 24f822ee).
- **Arreglo:** `SpectatorCleanup` (lee `BattleRegistry.battleMap` por reflexión, no hay getter público) saca a los dos
  jugadores de cualquier lista de espectadores en `startBattleOnMainThread`, justo antes de crear la ranked; log
  `[Spectate] … removed before the ranked battle`. Hecho encima de 2.2.0 (`561c1cd`, lo que corre en las 3 regiones).
  Ojo: la carpeta `CobbleRanked` (rama feat/menu-fancymenu, 2.1.x) quedó por detrás; allí hay el mismo arreglo como 2.1.19
  (`9b65660`), que no se despliega.
- **Verificado:** build + tests (nuevo `SpectatorCleanupTest`); Pruebas Hetzner arranca con 2.2.1 sin errores suyos.
  No probado en juego (hacen falta 3 jugadores).
- **ELO:** +18 a AndresJoestar46 (1465 → 1483, BD comprobada), apuntado en `COMPENSACIONES.md`.
- **Codex** (high, diff `561c1cd...HEAD`): «Sin hallazgos».
- **Armado** 23:15 UTC en Kanto y KalosFabric (`_pendiente-reinicio/plan-ranked221-<servidor>.txt`,
  `arma-ranked221-*.out` = ARMADO, md5 `c9d7e99e…`) para el reinicio del 17-11 07:30 / 07:40 UTC.
- **Pendiente tras el reinicio:** `aplica-<región>.log` OK con cobbleranked-2.2.1; `mc-logs.sh kalos grep "\[Spectate\]"`
  (que no salga «battleMap not found»); luego `bash ~/.claude/tools/git-a-main.sh E:/PROYECTOS-MC/Ranked/CobbleRanked
  --rama feat/tienda3 --tag prod-2.2.1`.

## 2026-11-12 · 2.2.0 EN PRUEBAS (Hetzner) con la tienda v3 encendida (hora RD ~21:50)
- Desplegado cobbleranked-2.2.0.jar (commit `561c1cd`, md5 acef1f3f) con `mc-deploy.sh … pruebas` (2.1.18 → 2.2.0, mod: reinicio de Pruebas 01:44-01:48 UTC, «Done» a las 01:48:37, jar viejo en replaced-jars; los avisos de luckperms.yaml/resetTimezone ya existían); `tienda3.yml` `activa: true` solo en Pruebas; pantalla en `pantallas-version.txt` a 171. Kanto y Kalos intactos. Log sin excepciones propias (las `SCEconomia connection adder` de la ventana son del núcleo de economía, no suyas). Guiones de compra en la copia local ya en verde (ver historial de RESOURCE-MC, «lote B5 (2b)»).

## 2026-11-12 · 2.2.0 · PokéNav v3, fase 7b lote B5: tienda de efectos v3 detrás de `tienda3.activa` (rama `feat/tienda3`, compilada y con tests, SIN desplegar)
- **Pedido:** lote B5 de la fase 7b (`E:/RESOURCE-MC/menus-fancymenu/rework-pokenav-v3/PLAN-TECNICO.md` §9.6 «Lote B5»; ficha de
  contrato `E:/tmp/pokenav-v3-fase6/contratos/E-futbol-escondite-ranked.md`): un segundo camino de la tienda, «v3» (pantalla
  de plantilla + diálogo único `sc_revisa`), detrás de un interruptor apagado por defecto. El camino de hoy, el vale, el
  cobro y la entrega no cambian.
- **Escrito:** `Tienda3.java`, `TiendaV3.java`, `EnvioV3.java` (en `src/main/java`), `Fm.envio()` y `Fm.fancy()`,
  `RankedExtra`: `t3`, `soloV3`, `pinta3` (dos pasos, como la lista de hoy), `sale`, `cotiza` con dos salidas;
  `RankedCommand` deja pasar a un cliente con solo las pantallas v3. Interruptor: `config/cobbleranked/tienda3.yml`.
  Entrada: `/ranked menu cosmeticos` sin momento. Hallazgos de Codex del plan aplicados: 2 (cotizar invalida una lista
  que aún se está leyendo), 4 («Hay otra compra en curso» en v3), 6 (el vale solo se suelta con saldo conocido y corto).
- **Compila (12-11 ~16:30 RD):** `./gradlew --offline build` → BUILD SUCCESSFUL, `build/libs/cobbleranked-2.2.0.jar`; `TiendaV3Test`
  13 y `Tienda3Test` 25, 0 fallos. Los dos primeros intentos fallaron con «Unresolved reference 'maillib'»: **causa**,
  el `.gitignore` del mod tiene `maillib/`, que deja fuera de git el fuente `src/main/kotlin/com/gashi/cobbleranked/integration/maillib/MailLibIntegration.kt`: un worktree nuevo no lo trae y hay que copiarlo del árbol principal (junto con `gradle/wrapper/gradle-wrapper.jar`, `gashilibs-1.0.7.jar` y `maillib-1.0.5.jar`).
- **SIN hacer:** nada probado en el juego ni desplegado; falta la revisión de Codex del código.
- Sigue en `E:/tmp/relevos/2026-11-12-pokenav-v3-fase7b-B5-2.md`.


## Estado actual
- **25-11 17:56 UTC:** fases 3 y 2 del plan anti win-trade v2 **en producción** en el bot Alertas SC
  (`SCAvisosPrivados` rama `feat/ranked-control` `25b85ee`): una tarjeta por partida en #ranked-control, puntuación
  0-100 en `wt_<scope>_score`, umbrales provisionales hasta ~02-12. Fases 4-5 sin empezar. Ver entrada de 25-11 13:50 RD.
- **25-11 17:35 UTC:** **2.4.45** (sin PvP en ranked + sin pérdida de objetos/premios) en Pruebas; **armada en Kanto y
  Kalos** para el reinicio del 26-11 07:30/07:40 UTC (`plan-ranked2445-*`). Después: logs sin errores y publicar la
  novedad «En ranked nadie puede atacarte ni pierdes objetos» (OK de Felix dado). Ver entrada «2026-11-25 17:30 UTC».
- **11-11 01:12 UTC:** **2.1.18** (el vigilante ya no juega el turno de los jugadores) en Pruebas y local; **armada en
  Kanto y Kalos** con SCShowdownNode 1.0.17 para el reinicio del 11-11 07:30/07:40 UTC (`plan-cambio1011-*`).
- **09-11 00:08 UTC:** **2.1.16** (lista de prohibidos con forma) corre en Pruebas Hetzner (md5 `a2a6456d…`) y en el
  servidor local; **armada en Kanto y Kalos** para el reinicio del 09-11 07:30/07:40 UTC
  (`_pendiente-reinicio/plan-ranked2116-<servidor>.txt`, `arma-ranked2116-*.out` = ARMADO; tras el reinicio
  `aplica.out` debe decir OK). Kanto y Kalos siguen en 2.1.15 hasta entonces.

## 2026-11-11 · 2.1.18 · tras un cambio el combate se cuelga y luego elige solo
- **Pedido (Felix):** jugadores de rankeds: tras un cambio manual tarda mucho y al volver elige automático.
- **Causa:** el cuelgue es del motor (ver SCShowdownNode 1.0.17). Lo de «elige solo» era nuestro: a los 15 s el
  vigilante reabría la puerta y además escribía una elección por cada jugador desde `lastRequests`, aunque los dos
  tenían una petición sin entregar (`request=set, mustChoose=false`). El 10-11 00:05 UTC esa elección vieja fue un
  cambio a un Pokémon debilitado («Can't switch: You can't switch to a fainted Pokémon»).
- **Arreglo (`TurnTimerService.checkForStall`, `SwitchSafety.kt`):** en una puerta de animación el primer empujón solo
  la reabre; nunca se elige por un jugador que aún tiene petición; si SCShowdownNode dice que el cambio quedó a medias
  (`unsafeToReopen`, por reflexión, opcional) no se reabre y se cierra sin ELO.
- **Verificado:** 28 tests JUnit; Pruebas y local arrancan con 2.1.18; Codex r3 «Sin hallazgos».
- **Pendiente:** tras el reinicio, `aplica-<región>.log` OK y `mc-logs.sh kanto grep "Watchdog] STALL"` (debería
  bajar a casi cero; los que queden deben decir «sin elegir por nadie» o cerrar sin ELO).

## 2026-11-09 · 2.1.16 · la lista «Pokémon prohibidos» del menú muestra la forma
- **Pedido (Felix):** tras pasar a entradas de forma (`LandorusNormal`, `DeoxysAttack`…), el menú las enseñaba como
  barrera con texto crudo, y juntaba dos formas de una especie en una sola tarjeta.
- **Cambio:** `RankedMenu.especieYForma` resuelve especie (prefijo normalizado más largo) y forma (nombre, aspect de
  la forma, prefijo, o palabra de forma base → standardForm). La tarjeta lleva el modelo de esa forma y como estado
  «Forma <nombre en español>» (`FORMAS_ES`: Avatar, Ataque, Escudo Supremo, Jinete Espectral…). Validación sin tocar.
- **Revisión Codex (high):** 1 hallazgo (Necrozma `dusk-fusion` no casaba con `Dusk-Mane`), arreglado con el match por
  aspects de la forma. Build + tests en verde. Simulación con las especies reales: las 16 entradas con forma resuelven
  bien. Pruebas Hetzner arrancó limpio con 2.1.16.
- **Pendiente:** captura del menú con el cliente de pruebas (estaba ocupado por otra sesión); Kanto/Kalos tras el
  reinicio: `mc-logs.sh kanto grep cobbleranked`.
- **08-11 22:32 UTC:** nuevas normas de rankeds (preset `default.yml`) activas en Kanto, Kalos y Pruebas (md5
  `5aa7affc…`). Ver entrada del 08-11.

## 2026-11-08 · nuevas normas de rankeds (singles y dobles), solo config
- **Pedido (Felix):** megas prohibidas = solo su lista (singles 14, dobles 12); singles: Deoxys solo Normal y Ataque,
  Landorus solo Avatar, se permiten Sheer Force, Battle Bond, Walking Wake e Iron Bundle; dobles: se permiten Moody,
  Battle Bond, Mewtwo, Kyurem, Zamazenta y Ursaluna Luna Sangrienta. Felix aclaró: Lucarionita Z prohibida en singles,
  «Mewtwoita Z» de dobles = Mewtwoita X.
- **Cambio:** `config/cobbleranked/season_presets/default.yml` (Kanto = Kalos, Pruebas igualado). En dobles la
  etiqueta `restricted` se quitó y los restringidos que siguen prohibidos van por nombre (Calyrex, Cosmog, Cosmoem,
  Dialga, Eternatus, Giratina, Groudon, Ho-Oh, Koraidon, Kyogre, Lugia, Lunala, Miraidon, Necrozma, Palkia, Rayquaza,
  Reshiram, Solgaleo, Terapagos, Xerneas, Yveltal, Zacian, Zekrom, Zygarde, Kyurem-White/Black, Zamazenta-crowned).
  `restrictedCount: 2` sigue: máximo 2 de Mewtwo/Kyurem/Zamazenta por equipo. Etiqueta `zamegasnuevas` se dejó
  (hoy no la lleva ninguna especie). Copias `default.yml.bak-normas-20261108-*`. Aplicado con `rankedadmin reload`.
- **Verificado:** reload limpio en los tres (`Loaded preset: default`, sin errores). Prueba con equipo real en el
  juego pendiente.
- **Corrección 23:43 UTC (md5 `f7a5bb11…`):** Felix vio Landorus Tótem rechazado. Causa: una entrada con guion
  (`Especie-Forma`) también compara las ASPECTS del Pokémon con `contains`, y Cobblemon guarda la marca de forma por
  defecto en todas las formas (Landorus Tótem lleva `mirror_forme=incarnate`; todo Deoxys `meteorite_forme=normal`).
  ⛔ Regla: para prohibir una forma concreta escribe la entrada SIN guion (`LandorusNormal`, `DeoxysAttack`,
  `KyuremWhite`, `ZamazentaCrowned`): así solo compara especie+nombre de forma. Simulación de la lógica de
  `isSpeciesBlacklisted` (`E:/tmp/ranked-normas/prueba.mjs`): versión anterior 5 fallos, nueva 0 de 17.
  Pendiente: en la lista del menú esas entradas salen como barrera con el texto crudo (`especie()` no las resuelve).
- **17-10 02:10 UTC:** Kanto y Kalos corren **2.1.3** (salida de los menús). **2.1.5** (caramelos de combate,
  órdenes de premio que fallaban en silencio, resultado entre servidores) corre en Pruebas y está **armada en Kanto y Kalos** para las 07:30 del
  17-10 (`_pendiente-reinicio/plan-ranked215-*.txt`).
  Las líneas de abajo sobre 2.0.98/2.0.99 son anteriores.
- 2.0.98 corriendo en Kanto y Kalos (desde el reinicio del 16-10 07:49, log limpio). **2.0.99 corriendo en Pruebas**
  (cola global en grupo `pruebas`) y **armada en Kanto y Kalos** con `aplica_al_reiniciar.sh`
  (`/home/ubuntu/_pendiente-reinicio/ranked-2099-<servidor>/`, `aplica.out` debe decir OK) para el reinicio del 17-10
  07:30, con `globalQueue` ya añadido a su `config.yaml` (copias `.bak-20261016-globalqueue`).
- Velocity: plugin **SCRankedProxy 1.0.0** cargado en caliente (ServerUtils, 16-10 17:44), proyecto
  `E:/PROYECTOS-MC/SCRankedProxy`.
- ⛔ Mods en producción: preparar SIEMPRE con `aplica_al_reiniciar.sh`, nunca con `mc-deploy.sh --mod` (regla 16-10). Rama `fix/gimmick-bans` (worktree `CobbleRanked-gimmick`), aún sin fusionar con
  `feat/menu-fancymenu` (2.1.0).
- `showdown/sim/side.js` parcheado en Kanto, Kalos y Pruebas (copias `.bak-ranked-20261006`).
- Regla: solo Kanto y Kalos abren/cierran/pagan temporadas. Pruebas lleva `seasonAuthority: false` en
  `config/cobbleranked/config.yaml` y sigue la temporada desde la BD.
- 2.1.0 (menús FancyMenu, rama `feat/menu-fancymenu`) **construido, sin desplegar en ningún sitio**. Necesita
  reinicio (mod Fabric) y que el launcher lleve las pantallas `sc_ranked*` antes de ir a producción.
- 2.1.1 (misma rama) **construido, sin desplegar**: pantallas de efectos de combate y misiones casuales. En el servidor
  local corre la 2.1.0; la 2.1.1 entra en su próximo reinicio (REINICIO-PENDIENTE.md).

## 2026-10-17 · 2.1.5 · resultado entre servidores pagado una sola vez
- **Origen:** hallazgo de la revisión Codex de 2.1.4. En el modo `crossServer` heredado (apagado en toda la red),
  `PlayerConnectionListener.checkAndDisplayBattleResult` leía `battle_result:<uuid>` de Redis, pagaba y lo borraba
  después tragándose el error: si el borrado fallaba, el siguiente login volvía a pagar.
- **Arreglo:** `RedisManager.take` (GET+DEL en un MULTI/EXEC, vale para cualquier Redis) y el resultado se consume
  ANTES de pagar. Sin revisión Codex aparte (es el arreglo que propuso; ahorro de suscripción).
- **Verificado:** build + 19 tests; Pruebas OVH reiniciado 02:06 UTC con 2.1.5 (md5 `679801c2…`), carga limpia.
- **Kanto y Kalos:** la 2.1.4 armada se desarmó (vigilantes parados, almacén a `_descartados/ranked-214-20261017/`) y
  se armó la **2.1.5** + `battle.yaml` (`plan-ranked215-<servidor>.txt`, `arma-ranked215-*.out` = ARMADO) para las
  07:30 del 17-10. Restos `ranked-2099-*` movidos a `_descartados/ranked-2099-restos/`. Servidor local: `battle.yaml`
  corregido (copia en `E:/servidor-local-pruebas/_backups/`), el jar sigue en 2.1.3 hasta su próximo reinicio.

## 2026-10-17 · 2.1.4 · caramelos de combate que no llegaban + órdenes de premio que fallaban en silencio
- **Pedido (auditoría de economía, M8 y M5):** "al reclamar, cada orden de premio se ejecuta dos veces" (20,6 M ₽,
  10.350 tokens, 5.800 SCC en 30 días) y "6.162 caramelos de ranked no llegan". Felix (17-10): no se recupera nada
  de nadie, solo se arregla.
- **Doble pago: ya estaba arreglado, comprobado con los logs.** Todos los casos de CobbleRanked de la auditoría son
  anteriores al 06-10 07:35/07:45, cuando corría la 2.0.90 con el despachador doble (arreglado en 2.0.91, e2f36e2:
  cada orden por UN solo despachador). Versión cargada por fichero de log: 05-10 = 2.0.90, desde el 06-10 = 2.0.95.
  El único caso posterior (12-10 13:22:56 Kalos, aquiles_0 150 TOKEN) es del **pase de batalla** (`/battlepass`
  justo antes, `Gave 64 [Exp. Candy M]`, llaves EVENTO), no de ranked. El reclamo ya era idempotente por id:
  `UPDATE pending_rewards SET claimed=TRUE WHERE id=? AND claimed=FALSE` (y `claimed_milestones` con clave
  primaria). Codex lo confirmó: ningún camino (cofre, FancyMenu, «Reclamar todo», hitos) ejecuta un reclamo dos veces.
- **Caramelos, causa:** `battle.yaml` (y los valores por defecto de `BattleRewardConfig`) traía
  `cobblemon give {player} rare_candy 1`, orden que no existe → `Unknown or incomplete command` en cada combate
  (Kanto 549, Kalos 5.613 en 31 días). Y `CommandExecutor` la daba por entregada: `executeWithPrefix` no lanza
  excepción con un error de sintaxis, así que no salía ningún ERROR.
- **Arreglo:** (1) `minecraft:give {player} cobblemon:exp_candy_m|rare_candy|exp_candy_s 1` (la misma forma que ya
  entrega el pase de batalla) en `battle.yaml` de recursos, en `BattleConfig.kt` y en el `config/cobbleranked/battle.yaml`
  de cada servidor (el fichero existente no se regenera solo). (2) `CommandExecutor.dispatchVanilla` analiza la orden
  antes de ejecutarla (`parseProblem`, sin efectos) y si no se entiende escribe
  `[CommandExecutor] Command ... does not parse (...) — not executed` en ERROR y devuelve false: los premios
  mal escritos ya no se pierden en silencio. Test `CommandExecutorParseTest`.
- **Revisión Codex (gpt-6.1-sol high, 1 ronda):** sin bloqueos. Sugerencias no aplicadas: reutilizar el parseo con
  `commandManager.execute(parse, cmd)` (no: Arclight engancha `executeWithPrefix`, prefiero no saltármelo);
  modo `crossServer` heredado (apagado) podría repetir premios si falla el borrado en Redis (anotado, no se usa).
- **Verificado:** `gradlew build` con 19 tests en verde; jar 2.1.4 md5 `7bd11f13…`. Pruebas OVH reiniciado con 2.1.4
  y el `battle.yaml` nuevo (copia en `/home/ubuntu/_backups/ranked-214-pruebas-*`): carga `cobbleranked 2.1.4`,
  `[GlobalQueue] Enabled`, sin excepciones de ranked; en consola `minecraft:give <nadie> cobblemon:rare_candy 1`
  → «No player was found» (se entiende) y la vieja → «Unknown or incomplete command».
- **Kanto y Kalos:** armados con `aplica_al_reiniciar.sh` para el reinicio de las 07:30 del 17-10 (jar + battle.yaml,
  copia propia por servidor en `_pendiente-reinicio/ranked-214/<servidor>/`, planes `plan-ranked214-<servidor>.txt`,
  `arma-ranked214-*.out` = ARMADO).
- **Pendiente tras las 07:30:** `aplica-Kanto.log`/`aplica-KalosFabric.log` con OK de los dos ficheros; log con
  `cobbleranked 2.1.4`; tras el primer combate ranked, líneas `Gave 1 [Rare Candy] to <jugador>` y ningún
  `cobblemon give ... <--[HERE]` ni `does not parse`. Servidor local (`E:/servidor-local-pruebas`) sigue con el
  battle.yaml viejo.

## 2026-10-17 · 2.1.3 · rama de menús + producción 2.0.96-2.0.99 (en Pruebas OVH)
- **Pedido:** salida de los menús (PLAN-SALIDA A1): la 2.1.2 de menús no tenía los bloqueos de Mega+Tera y objetos ni la
  cola común; sacarla tal cual los quitaba.
- **Fusión:** `fix/gimmick-bans` en `feat/menu-fancymenu` (77a9103). Solo chocó la versión. Además `QueueChecks` (lo que
  usan las pantallas FancyMenu al entrar en cola) delega ahora en `BannedInventory`: el mismo bloqueo que los cofres
  (dispositivos de gimmick, todos los curativos/estado/revivir/combate, Trinkets y Accessories), en ranked y casual.
- **Comprobado:** gradlew build con 16 tests en verde; `git cherry` sin nada pendiente; en Pruebas OVH carga
  `cobbleranked 2.1.3` y `[GlobalQueue] Enabled: server 'pruebasmods', group 'pruebas'`.
- **Pendiente:** Kanto y Kalos, en la ventana de los menús (`/home/ubuntu/_salida-menus/`, sin armar). Probar la cola en el juego.

## 2026-10-16 · `/ranked menu` mira la versión de pantallas (rama de menús, sin versión nueva)
- **Pedido:** auditoría `E:/RESOURCE-MC/menus-fancymenu/salida-produccion/AUDITORIA-DATOS-VIVOS.md` §3.1: la orden `… menu` (la que mandan las casillas del menú principal) se saltaba la
  comprobación de pantallas; un cliente sin FancyMenu o con pantallas viejas recibía `openguiscreen` de una pantalla
  que no tiene y no veía nada.
- **Arreglo (6f8149b):** `RankedCommand.menuOCofre`: sin `Fm.tieneFancyMenu` (saludo + versión de pantallas) abre
  `RankedGui` (con el permiso USE, como `/ranked`).
- **Versión:** no se sube. La rama de menús solo puede salir como 2.1.3 tras fusionar `fix/gimmick-bans` (PLAN-SALIDA
  A1); esa 2.1.3 ya llevará este arreglo. Compila (compileKotlin); el jar 2.1.2 de build/libs no se ha tocado.

## 2026-10-16 · 2.1.1 · Efectos de combate y misiones casuales en FancyMenu
- **Pedido (auditoría de cofres):** CosmeticsGui + confirmación y CasualMissionsGui solo existían en cofre; `/ranked` y `/casual` abrían siempre cofres.
- **Cambio:** `presentation/fancymenu/RankedExtra.kt`: `/ranked menu cosmeticos ...` (`sc_ranked_cosmeticos`, compra con vale de un solo uso → `sc_ranked_cosmeticos_confirmar` → `CosmeticService.purchase`, cobro atómico y devolución si falla; compra, equipar y quitar en exclusión mutua por jugador) y `/ranked menu misiones ...` (`sc_ranked_misiones`, reclamo por vale → `MissionService.claimMissionReward`). `/ranked`, `/casual` y `/casual missions` abren las pantallas si el jugador las usó en este servidor (`config/cobbleranked/usan-menus.txt`) y su cliente tiene FancyMenu.
- **Revisión Codex (dinero, 1 ronda):** 2 arreglados (compra y equipar podían cruzarse; equip fallido decía «puesto»). 1 heredado sin tocar: si el jugador se desconecta durante el reclamo de una misión, queda reclamada sin entregar (MissionService, también por cofre).
- **Verificado:** compila. Mod de Fabric: no se carga en caliente. **Pendiente:** reinicio del servidor local y prueba en juego.

## 2026-10-16 · 2.1.0 · pantallas FancyMenu del menú del servidor (lote 3)
**Pedido:** cada función del menú principal con su pantalla FancyMenu propia (diseño Codex lote 3 v2, aprobado por
Felix). Pantallas en `E:/RESOURCE-MC/menus-fancymenu/familias/ranked.js`.
- **Nuevo:** `/ranked menu ...` (`presentation/fancymenu/RankedMenu.kt` + `Fm.kt`): hub, cola competitiva/casual,
  partida lista, selección de equipo (con el equipo del rival), líder, top 16, historial (últimos 10, BattleRecord),
  catálogo de premios (rango/temporada/hitos), buzón con «Reclamar todo» y lista negra. Variables `sc_rk_*` por el
  dispatcher vanilla (`execute as <uuid> run fmvariable ...`, silencioso); solo se reenvía lo que cambia (caché por
  jugador, se borra al entrar y salir). `/ranked` y `/casual` siguen abriendo los cofres.
- **Pantallas de partida:** MatchReadyGui/TeamSelectionGui/LeadSelectionGui abren la pantalla FancyMenu en vez del
  cofre si el cliente hizo el handshake de FancyMenu (`PacketHandler.isFancyMenuClient`, por reflexión) y
  `config/cobbleranked/fancymenu.properties` tiene `inMatchScreens=true` (se crea solo; `false` = todos con cofre).
  Misma máquina de estados y temporizadores; `/ranked menu` devuelve al paso activo si cierran la pantalla.
- `RestrictionService.isCommandBlocked` deja pasar solo `ranked menu listo|equipo|lider` durante el ready check y la
  arena (si no, los botones no llegaban y caducaba el ready check).
- `RewardManager.claimReward/claimMilestone`: parámetros `avisar` (sin chat, el resultado va a `sc_aviso`) y
  `alEntregar` (resultado real de la entrega). **Arreglo:** un hito reclamado justo cuando el jugador se
  desconectaba se marcaba como reclamado sin ejecutar sus comandos; ahora se entrega igual (como claimReward).
- `feature/queue/QueueChecks.kt`: reglas de entrada a cola (objetos prohibidos en inventario, trinkets,
  accesorios, anuncio, música) para el menú; RankedGui/CasualGui sin tocar.
- **Revisión Codex ultra:** 1 BLOCKER (comandos bloqueados en ready check) + 7 bugs (Redis en el hilo del servidor,
  objeto prohibido en el cursor, respuestas tardías que tapaban la pantalla de partida, permisos casual, entrega
  fallida dada por buena, carrera con trySyncIfOffSeason, inundación de consultas): todos arreglados.
- **Verificado:** `./gradlew build` (tests incluidos) OK; SOLO=ranked sin errores ni solapes; compara 79–96 %.
  **Pendiente (solo en el juego, tras reinicio):** abrir cada pantalla, cola real con dos jugadores (ready, equipo,
  líder), reclamar en el buzón.

## 2026-10-16 · 2.0.99 · rankeds globales Kanto + Kalos
**Pedido:** cola global entre Kanto y Kalos; teletransportar al jugador a la región y arena del combate, y no empezar
hasta que los dos estén en su posición; usar Velocity correctamente. Decisiones de Felix: región del combate **al azar**
entre las dos (con arena libre); el que viaja **vuelve a su región y sitio**; **Pruebas con cola aparte**.

**Diseño:** el modo `crossServer` heredado (servidor de combate fijo + lobbies, nunca usado, con dos bucles de
emparejamiento que compiten y transfer por `Connect`, que no funciona desde Arclight) se deja apagado. Nuevo
`feature/global/GlobalQueueService` + `GlobalRedis` (`globalQueue` en `config.yaml`):
- Cada región mantiene su cola local (GUIs, restricciones, objetos prohibidos sin cambios) y publica a Redis
  (`scranked:<grupo>:entry:<uuid>` + set `queue`, TTL 20 s reescrito cada 5 s). Un solo servidor empareja por segundo
  (lock `mmlock`) con el `MatchmakingService` de siempre y publica `MATCH`.
- Misma región → partida local normal. Regiones distintas → host al azar con arena libre; el otro viaja con el plugin
  **SCRankedProxy** de Velocity (Redis `proxy:transfer` → `player.createConnectionRequest(...).connect()` → `proxy:result`).
  El host espera su `JOIN` (el equipo es definitivo en el JOIN: CustomCoreSCC lo descarga antes), 3 s para que
  CustomCoreSCC termine su teletransporte de entrada, y arranca `startMatch` normal (pantalla de listo, arena, equipos).
- Al cerrar la partida, el viajero vuelve a su región (registro `travel:<uuid>`, borrado solo al volver a casa) y
  CustomCoreSCC lo deja donde estaba. Barrido cada 30 s para quien quede fuera de su región sin combate.
- Redis caído → la región vuelve a emparejar en local. Sin plugin del proxy activo → solo parejas de la misma región.
- **Posición en la arena:** antes solo se miraba el mundo. Ahora `ensureAtArenaPositions` exige a cada jugador a
  ≤1,5 bloques de su sitio en dos comprobaciones seguidas (re-teletransportando), y `atArenaPositionsNow` lo vuelve a
  comprobar dentro de la misma tarea que crea el combate; si falla, se cancela sin penalización. Vale también para
  partidas locales.

**Revisiones de Codex (gpt-6.1-sol):** 2 rondas sobre CobbleRanked (9 + 3 hallazgos, todos corregidos: escrituras a Redis
fuera del hilo del servidor y en orden, reconstrucción de la cola, reclamos con caducidad, retirada atómica
`takeForMatch`, viaje solo con registro de vuelta guardado…) y 1 sobre SCRankedProxy (5, corregidos).
**Fallo encontrado en Pruebas:** el receptor de Redis se llamaba a sí mismo (`onMessage` dentro del `JedisPubSub`) →
StackOverflowError, y devolvía al pool una conexión en modo suscripción. Corregido (parámetro `handler`, conexión propia).

**Verificado:** build + tests; Pruebas: arranca, `server:pruebasmods` y suscripción a `events`/`proxy:result` en Redis;
prueba con 2 jugadores ficticios → `Pair ... -> host pruebasmods` y cancelación limpia (no conectados), sin errores.
Velocity: `Successfully loaded scrankedproxy`, `proxy:alive`=1.0.0, orden de prueba a `kanto` → `NOT_ONLINE`, a `hub`
→ `REFUSED` (no permitido). Kanto y Kalos: vigilantes `aplica.sh` armados (`ARMADO ... 1 jars`) y config añadida.
**Sin verificar:** un emparejamiento real entre regiones (necesita jugadores). Tras las 07:30: `aplica.out` OK, log
`[GlobalQueue] Enabled` en las dos, y buscar `Pair ... -> host`, `Transfer request`, `arrived for match`, `Cross-region
match ... started`.

## 2026-10-15 · 2.0.97 · pociones al volver a la cola y Revivir Máximo permitido
**Pedido:** que volver a la cola también compruebe pociones; reportan que el Revivir Máximo se puede usar en ranked.

**Causa:** (1) `MatchReadyGui.requeueAfterCancel` solo comprobaba dispositivos de mecánicas (2.0.96). (2) Cada
interruptor de consumibles (`blockRevivalItems`…) solo bloqueaba los ids escritos a mano al lado: los servidores
listan `cobblemon:revive` pero no `cobblemon:max_revive`, ni Cura Total, Despertar, Antiquemar, objetos X, Éter,
Elixir…
**Corrección (Felix, mismo día):** el Revivir Máximo NO se podía usar en combate: la restricción de fase `arena`
(`restrictions.yaml`, `blockItemUse: true`) ya deniega el uso de objetos durante la partida. Mi afirmación de que
"Cobblemon deja usar objetos en PvP" era falsa para ranked (la "Bag Clause" es otra vía, no hace falta). La Dynamax
tampoco se podía usar (Dynamax Clause); el problema reportado era solo poder ENTRAR con la banda. Así que 2.0.97/98
endurecen lo que se puede llevar al entrar, no arreglan un uso real en combate.

**Decisión de Felix:** prohibir la lista completa al entrar (no activar Bag Clause).
**Arreglo:** nuevo `feature/queue/BannedInventory` = única comprobación de inventario (inventario + Trinkets +
Accessories). Cada interruptor añade toda su familia desde las etiquetas del propio Cobblemon: curación
`#cobblemon:potions` + zumo de baya, leche Mu-mu, remedios, raíz energía, puerro medicinal; estado
`#cobblemon:restores` + polvo curación; revivir `#cobblemon:revives` (Revivir y Revivir Máximo) + hierba revivir; y
el nuevo `blockBattleItems` (por defecto true) `#cobblemon:battle_items` (objetos X, Directo, Protección X) + Éter,
Éter Máx., Elixir, Elixir Máx. Lo usan: unirse a la cola en `RankedGui` (y el objeto en el cursor), el re-encolado de
`MatchReadyGui` y la última puerta de `StartHandler`. El menú de lista negra muestra cada objeto bloqueado. Casual
no cambia (sigue con su propia lista).

**Verificado:** build + tests (3 nuevos en `BannedInventoryTest`); ids comprobados contra el jar de Cobblemon
(etiquetas y registro de objetos); 2.0.97 carga en Pruebas sin errores; un solo jar en Kanto y Kalos.

**2.0.98 (mismo día, pedido de Felix: "la casual también, obvio"):** `CasualGui`, el re-encolado de casual y la
puerta de `StartHandler` usan también `BannedInventory` (solo RANDOM queda fuera; no se usa). Con OK de Felix se
añadió `"blacklist_blocked_battle_item": "&6Objeto de combate bloqueado"` al `config/cobbleranked/language/en-Us.json5`
de Kanto, Kalos y Pruebas (copia `.bak-20261015-battleitem`; la carpeta anidada `language/language/` no se carga).
Pruebas: 2.0.98 arranca, idioma cargado sin errores. Revisión de Codex (gpt-6.1-sol xhigh) sobre 82acd70..HEAD: sin
fallos (el límite de uso del primer intento ya se había levantado).

## 2026-10-15 · 2.0.96 · Mega + Tera en el mismo Pokémon y Dynamax Band en ranked
**Pedido:** reportan un Garchomp usando Mega y Tera a la vez en ranked, y que se puede entrar con la Dynamax Band en
el inventario (Dynamax prohibido). Después: "comprueba también otros baneos que no funcionen".

**Causa 1 (Mega + Tera):** GenesisForms corre con `allow_mega_outside_battles: true`. Megaevolucionar fuera de
combate guarda la feature `mega_evolution`; el Pokémon entra al combate ya como especie Mega, Showdown pone
`canMegaEvo = null`, y `canTerastallize` solo bloquea la Tera cuando `canMegaEvo` está puesto: queda libre para
teracristalizar. **Arreglo:** `GimmickSanitizer.sanitizeClone` quita `mega_evolution` del CLON (`updateAspects` +
`updateForm`, como `revertMega` de GenesisForms) y lo registra como `Saneado …: mega-fuera-de-combate`. La party real
no se toca.

**Causa 2 (Dynamax Band):** el baneo de inventario dependía de `blacklist.inventoryItems` escrito a mano en
`season_presets/default.yml`: singles tenía `genesisforms:dynamax_band`, dobles no, y nadie listaba el Z-Ring aunque
`zMoves: false`. Además, volver a la cola desde `MatchReadyGui.requeueAfterCancel` no comprobaba objetos.
**Arreglo:** nuevo `GimmickDevices` deriva los dispositivos prohibidos (Mega Ring/Key Stone…, Z-Ring/Z-Power
Ring/Sparkling Stone, Dynamax Band, Tera Orb) de los interruptores `megaEvolution/zMoves/dynamax/terastallize` del
formato. Se usa en las 3 comprobaciones de cola de `RankedGui`, en el re-encolado de `MatchReadyGui` y como última
puerta en `StartHandler` (solo ranked): si alguien lleva uno, la partida se cancela sin ELO ni penalización y se le
dice qué guardar.

**Auditoría de otros baneos:** objetos equipados (megapiedras `*ite`, cristales `*ium-z`, Tera Orb/shards) en
`TeamValidator`: los patrones coinciden con los ids reales de GenesisForms, funcionan. Dynamax y Tera en combate
siguen bloqueados por las clauses de Showdown; `gmaxFactor` se quita del clon.

**Verificado:** build + tests OK; 2.0.96 carga en Pruebas sin errores; un solo jar por servidor en Kanto y Kalos.
**No verificado desde aquí:** un combate real (hacen falta dos jugadores). Tras las 07:30, buscar en los logs
`mega-fuera-de-combate` y `carries banned gimmick devices`. Revisión de Codex no hecha: sin créditos hasta el 22-10.

**Pendiente:** el re-encolado sigue sin comprobar pociones/consumibles (solo dispositivos); la cabecera de
`season_presets/default.yml` en los servidores menciona un `GimmickItemsConfig` que no existe (editarla necesita OK);
portar `GimmickDevices` a `QueueChecks.bannedEntries` al fusionar con 2.1.0.

## 2026-10-14 · premios x2: NO reproducido con 2.0.95 (investigación cerrada por Felix)
**Pedido:** "las recompensas de rango no son lo único que se está dando x2, también las diarias; hay un error en la
entrega de las diarias".

**Resultado: no se encontró ningún doblado atribuible a CobbleRanked después del arreglo del 06-10.** Felix decide
darlo por restos de antes de esa fecha, cuando sí se doblaba todo (2.0.91, dispatcher doble). Nada que arreglar.

Comprobado (BD `cobbleranked` en 51.79.83.226 y logs de Kanto/Kalos):
- **Diarias del mod: descartadas.** `player_missions` tiene **0 filas**. El sistema de misiones diarias/semanales
  del mod no se ha usado nunca, así que no puede ser el origen. Lo que la gente llama "diarias" viene de otro sitio.
- **Rango: sin duplicados.** `pending_rewards` tipo `rank`: 66 filas, todas reclamadas, ninguna repetida.
- **Temporada: sin duplicados tampoco.** Parecían 58 parejas duplicadas agrupando por `uuid+season+commands`, pero
  **es un premio por FORMATO**: el formato va dentro del `id` (`season_SINGLES_…` / `season_DOUBLES_…`) y la tabla no
  tiene columna de formato. Los comandos coinciden porque el premio de participación es igual en ambos. OJO para
  futuras consultas: agrupar por `commands` da falsos positivos; hay que mirar el `id`.
- **Entrega: una sola vez.** Ningún comando de consola repetido hoy en Kanto ni Kalos. Los repetidos que aparecen en
  los rotados del 06 y 07-10 son **premios de cajas** de otro plugin (ᴄᴀᴊᴀ ᴇᴠᴇɴᴛᴏ): el saldo sube en cada uno, son
  recompensas distintas, no un comando lanzado dos veces. `CustomRaids` y `CobblemonRoyale` también reparten
  `essentials:economy give`, así que un doblado visto en el log no es necesariamente nuestro.
- **Versión:** Kanto, Kalos y Pruebas corren 2.0.95 (Kanto desde el 14-10 07:36, Kalos 07:44, Pruebas 23:30).

**Sin auditar todavía** (si vuelve el reporte, empezar por aquí): los **hitos/milestones** (166 reclamados en
`claimed_milestones`, único camino de premio del mod sin revisar) y los premios de fin de combate (3.000/9.000 SCC).

## 2026-10-06 · 2.0.95 · reglas de tiempo (aprobadas por Felix "tal cual")
- **Abuso reportado:** (a) agotar el tiempo daba EMPATE (era el cuelgue del cambio forzado, ya arreglado en 2.0.93);
  (b) hacer daño y luego jugar lento hasta el tiempo de partida ganaba por vida: el reloj por jugador (450 s, +20 s)
  casi nunca llegaba a 0 antes de los 15 min (0 derrotas por reloj desde el 20-09).
- **Config** (`season_presets/default.yml` en Kanto, Kalos y Pruebas, copia `.bak-tiempos-20261006`):
  individuales playerTimer 300, incremento 10, turno 60, cambio forzado 25, partida 25 min; dobles 420, +10, turno 90,
  partida 30 min. AFK sin cambios (3/5/120). El mod lee los presets solo al arrancar (o con el reload de admin).
- **Código:** reloj por jugador en milisegundos reales y monotónicos (`ClockMath.PlayerClock`); sin incremento cuando
  el servidor elige por ti; llegar a 0 es definitivo (una jugada tardía no salva ni llega a Showdown); avisos en
  español a 60 s y 15 s; "Has perdido por tiempo" / "<rival> se quedó sin tiempo". Al acabar el tiempo de partida:
  pierde quien gastó ≥60 s más Y ≥1,5× el reloj del rival (`matchTimerStallMarginSeconds`/`matchTimerStallRatio`);
  si no, Pokémon vivos → % de vida → empate; nunca pisa un resultado que Showdown ya decidió. El temporizador de
  partida ya no se para en silencio sin jugadores o sin combate: cierra el match sin ELO.
- **Verificado:** 13 tests JUnit (`./gradlew test`); Pruebas arranca con 2.0.95, "Loaded preset: default" sin
  errores. Codex: 3 rondas, sin BLOCKERs. md5 cb78e1b8….

## 2026-10-06 · 2.0.94 · seguimientos aprobados por Felix
- **Premios borrados:** 100 premios de temporada SIN reclamar de jugadores con 0 partidas esa temporada (T2: 69 filas,
  T3: 31; 63 jugadores). Copia en `E:/PROYECTOS-MC/Ranked/backups/pending_rewards_zero_match_20261006.{sql,tsv}` y
  en `~/backups-ranked/` de OVH-A. Los reclamados no se tocaron (416 filas `season` reclamadas siguen igual).
  Criterio: `max(matches)` de esa temporada en todos los formatos = 0.
- **Showdown:** `side.js:625` `slotText.length` → `(slotText !== void 0 && slotText.length > 2)` con
  `/home/ubuntu/side_fix.js` (idempotente, conserva `Version: 1.2.5`, así GenesisForms lo salta). Antes: el arnés
  congela; después: `default` en cambio forzado elige y sigue. md5 nuevo 27d93694…. El `side.js` que trae
  GenesisForms (jar `GenesisForms-1.2.6-1.8.0-sc1`, y la fuente en GenesisForms-master) TIENE el mismo fallo: si algún
  día se borra la marca o el fichero, volvería. No se ha recompilado el jar.
- **Autoridad de temporada:** nueva clave `seasonAuthority` (config.yaml, por defecto true). Con false no crea, cierra
  ni reparte temporadas, no reconcilia premios al arrancar ni aplica decay de ELO, y toma la temporada de la BD.
  Verificado en Pruebas: "Season authority on this server: false", carga Season 4 de la BD, decay no arranca.
  Codex: sin BLOCKERs.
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
