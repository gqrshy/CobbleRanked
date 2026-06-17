package com.gashi.cobbleranked.presentation.gui

/**
 * Marker interface implemented by every CobbleRanked-managed screen handler.
 *
 * The global `InventoryClickMixin` cancels slot clicks for players that have a drop
 * restriction (typically while in the arena). That blanket-block is correct for the
 * player's own inventory and external containers, but it also blocks our own GUIs
 * (RankedGui, PendingRewardsGui, ...) which never let the player drop items in the
 * first place — they only invoke configured click handlers.
 *
 * Screen handlers tagged with this interface are skipped by [InventoryClickMixin]
 * so reward-claim clicks always go through, even if a stale restriction is set.
 */
interface CobbleRankedManagedScreen
