package com.oriva.feature.plan

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanDetailIdentityTest {

    @Test
    fun matchesBothOfflineRouteIdAndServerRemappedCanonicalIdWithinSameScope() {
        val scopeA = "ns:abc\n101"
        val scopeB = "ns:abc\n202"

        // Before sync remap (-1L -> -1L)
        assertTrue(matchesPlanDetailIdentity(candidateId = -1L, candidateScope = scopeA, routePlanId = -1L, resolvedPlanId = -1L, currentScope = scopeA))

        // After sync remap (-1L -> 42L): both pre-remap snapshot (-1L) and post-remap snapshot (42L) remain valid
        // so open deleteTarget and protected-action prompts are never dropped mid-interaction!
        assertTrue(matchesPlanDetailIdentity(candidateId = -1L, candidateScope = scopeA, routePlanId = -1L, resolvedPlanId = 42L, currentScope = scopeA))
        assertTrue(matchesPlanDetailIdentity(candidateId = 42L, candidateScope = scopeA, routePlanId = -1L, resolvedPlanId = 42L, currentScope = scopeA))

        // Unrelated planId or switched dataScope MUST be rejected
        assertFalse(matchesPlanDetailIdentity(candidateId = 99L, candidateScope = scopeA, routePlanId = -1L, resolvedPlanId = 42L, currentScope = scopeA))
        assertFalse(matchesPlanDetailIdentity(candidateId = 42L, candidateScope = scopeB, routePlanId = -1L, resolvedPlanId = 42L, currentScope = scopeA))
        assertFalse(matchesPlanDetailIdentity(candidateId = null, candidateScope = scopeA, routePlanId = -1L, resolvedPlanId = 42L, currentScope = scopeA))
    }

    @Test
    fun localToServerRemapDoesNotWipeDialogsWhileRouteOrScopeChangeWipesCleanly() {
        val scopeA = "ns:abc\n101"
        val scopeB = "ns:abc\n202"

        // Background sync remaps -1L -> 42L on the same route (-1L, scopeA): MUST NOT reset state/dialogs!
        assertFalse(
            shouldResetPlanDetailState(
                previousRouteKey = -1L to scopeA,
                nextRouteKey = -1L to scopeA,
                loadedPlanId = -1L,
                loadedPlanScope = scopeA,
                resolvedPlanId = 42L,
            )
        )
        assertFalse(
            shouldResetPlanDetailState(
                previousRouteKey = -1L to scopeA,
                nextRouteKey = -1L to scopeA,
                loadedPlanId = 42L,
                loadedPlanScope = scopeA,
                resolvedPlanId = 42L,
            )
        )

        // Navigating to a different route planId OR switching account dataScope MUST reset state/dialogs!
        assertTrue(
            shouldResetPlanDetailState(
                previousRouteKey = -1L to scopeA,
                nextRouteKey = 77L to scopeA,
                loadedPlanId = 42L,
                loadedPlanScope = scopeA,
                resolvedPlanId = 77L,
            )
        )
        assertTrue(
            shouldResetPlanDetailState(
                previousRouteKey = -1L to scopeA,
                nextRouteKey = -1L to scopeB,
                loadedPlanId = 42L,
                loadedPlanScope = scopeA,
                resolvedPlanId = -1L,
            )
        )
    }
}
