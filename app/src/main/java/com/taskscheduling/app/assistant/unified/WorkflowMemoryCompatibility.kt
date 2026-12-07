package com.taskscheduling.app.assistant.unified

import com.taskscheduling.app.domain.model.DeviceProfile
import com.taskscheduling.app.domain.model.Workflow
import com.taskscheduling.app.domain.model.WorkflowStep
import com.taskscheduling.app.v2.V2UiNode

/**
 * Compatibility & semantic selector resolver for Workflow Memory (Phase 4).
 * Preserves existing WorkflowPersistenceRepository JSON schema while checking device,
 * Android/OEM skin compatibility, and live Accessibility semantic selectors before replay.
 */
object WorkflowMemoryCompatibility {

    data class CompatibilityCheck(
        val compatible: Boolean,
        val reason: String
    )

    fun checkCompatibility(workflow: Workflow, currentDevice: DeviceProfile): CompatibilityCheck {
        if (workflow.steps.isEmpty()) {
            return CompatibilityCheck(false, "Workflow has no steps")
        }
        val stored = workflow.deviceProfile
        if (stored != null && stored.manufacturer.isNotBlank() && currentDevice.manufacturer.isNotBlank()) {
            if (!stored.manufacturer.equals(currentDevice.manufacturer, ignoreCase = true) ||
                !stored.model.equals(currentDevice.model, ignoreCase = true)
            ) {
                return CompatibilityCheck(
                    false,
                    "Device mismatch (${stored.manufacturer} ${stored.model} vs ${currentDevice.manufacturer} ${currentDevice.model})"
                )
            }
        }
        return CompatibilityCheck(true, "Compatible")
    }

    /**
     * Resolves a workflow step against the LIVE Accessibility UI tree using semantic selectors
     * (text, contentDescription, resourceId) before falling back to bounds/coordinates.
     * Returns null if a required UI target is missing so the orchestrator marks the workflow stale
     * and switches to Learning Mode instead of blindly replaying stale coordinates.
     */
    fun resolveStepSemantically(step: WorkflowStep, liveNodes: List<V2UiNode>): WorkflowStep? {
        val target = step.targetElement?.trim().orEmpty()
        if (target.isBlank()) return step // Non-selector action (HOME, BACK, WAIT, etc.)

        val q = target.lowercase()
        val matched = liveNodes.firstOrNull { n ->
            val t = n.text.trim().lowercase()
            val d = n.contentDesc.trim().lowercase()
            val r = n.resourceId.substringAfterLast('/').trim().lowercase()
            t == q || d == q || r == q || t.contains(q) || d.contains(q) || r.contains(q)
        } ?: return null

        return step.copy(
            startX = matched.centerX,
            startY = matched.centerY,
            isVerified = true
        )
    }
}
