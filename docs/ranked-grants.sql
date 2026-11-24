-- Grants of the staff bot «Alertas SC» (scpd_bot) on the anti win-trade v2 tables
-- (docs/PLAN-ANTIWINTRADE-V2.md §2, approved by Felix 2026-11-24). Safe to re-run.
-- Apply on OVH-A AFTER the migration that creates the tables (the mod creates them when its telemetry
-- starts): sudo -u mysql mariadb < ranked-grants.sql   — then test by connecting as scpd_bot.
-- Phase 1 is READ-ONLY for the bot (2.4.3, Codex cierre 1): SELECT only. The insert-only rights on
-- score/review (plan §2) are granted in phase 2, when the bot that writes them ships (section below).
-- No UPDATE or DELETE anywhere, ever. Phase 2 moves this file to SCAvisosPrivados/docs/ (branch feat/ranked-control).
--
-- Phase 1 (CobbleRanked 2.4.x): match, match_log, score, review read-only (+ the v1 log, seasons, format_stats).
GRANT SELECT ON `cobbleranked`.`wt_red_match` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT ON `cobbleranked`.`wt_red_match_log` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT ON `cobbleranked`.`wt_red_log` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT ON `cobbleranked`.`wt_red_score` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT ON `cobbleranked`.`wt_red_review` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT ON `cobbleranked`.`wt_pruebas_match` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT ON `cobbleranked`.`wt_pruebas_match_log` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT ON `cobbleranked`.`wt_pruebas_score` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT ON `cobbleranked`.`wt_pruebas_review` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT ON `cobbleranked`.`format_stats` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT ON `cobbleranked`.`seasons` TO `scpd_bot`@`135.181.51.104`;
GRANT SELECT (`uuid`, `red`, `ts`) ON `sclogin`.`conexion` TO `scpd_bot`@`135.181.51.104`;
-- wt_pruebas_log exists only once Pruebas has evaluated a match with the v1 guard; add it then:
-- GRANT SELECT ON `cobbleranked`.`wt_pruebas_log` TO `scpd_bot`@`135.181.51.104`;
-- Phase 1 also removes any INSERT given by the 2.4.0/2.4.1 version of this file (no error if absent: run
-- each line on its own, a REVOKE of a missing right fails harmlessly):
-- REVOKE INSERT ON `cobbleranked`.`wt_pruebas_score` FROM `scpd_bot`@`135.181.51.104`;
-- REVOKE INSERT ON `cobbleranked`.`wt_pruebas_review` FROM `scpd_bot`@`135.181.51.104`;
--
-- Phase 2 (bot that scores and records staff orders), for both scopes, only when it ships:
-- GRANT SELECT, INSERT ON `cobbleranked`.`wt_<s>_score` TO `scpd_bot`@`135.181.51.104`;
-- GRANT SELECT, INSERT ON `cobbleranked`.`wt_<s>_review` TO `scpd_bot`@`135.181.51.104`;
--
-- Phase 4 (2.4.x) adds, for both scopes: SELECT on _rated, _staff_void, _podium, _podium_excl, _final,
-- _season_mode.
