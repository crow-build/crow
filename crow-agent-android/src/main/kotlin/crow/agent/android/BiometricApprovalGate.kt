package crow.agent.android

import crow.agent.AgentClock
import crow.agent.ApprovalProofVerifier
import crow.agent.PendingApproval
import crow.agent.SystemAgentClock
import crow.system.BiometricRequest
import crow.system.BiometricResult
import crow.system.Biometrics

/**
 * Turns a passed biometric or screen-lock prompt into the proof an [crow.agent.AgentRunner] needs
 * before it runs a [PendingApproval.requiresBiometrics] call (`RAVEN-R7.md` §5).
 *
 * [confirm] shows the prompt and, only on [BiometricResult.Authenticated], keeps an in-memory proof
 * bound to (agent, approval, SHA-256 of the arguments) that expires after [validityMillis]. The app
 * then enqueues an approving `InboxEvent.ApprovalDecision`; the runner consumes the proof once when
 * it absorbs that decision. Proofs never touch disk, so a decision that outlives the process, or
 * one written by anything else, asks again. Pass the same gate to [AgentHost] as its
 * `approvalProofs`.
 */
public class BiometricApprovalGate(
    private val biometrics: Biometrics,
    private val clock: AgentClock = SystemAgentClock,
    private val validityMillis: Long = DEFAULT_VALIDITY_MILLIS,
) : ApprovalProofVerifier {
    init {
        require(validityMillis > 0) { "validityMillis must be positive" }
    }

    private data class Key(val agentId: String, val approvalId: String)

    private class Proof(val argumentsSha256: String, val expiresAtMillis: Long)

    private val lock = Any()
    private val proofs = HashMap<Key, Proof>()

    /**
     * Shows [request] for [pending] of [agentId] and returns the person's answer; on
     * [BiometricResult.Authenticated], the call can be approved within [validityMillis].
     */
    public suspend fun confirm(
        agentId: String,
        pending: PendingApproval,
        request: BiometricRequest,
    ): BiometricResult {
        val result = biometrics.authenticate(request)
        if (result == BiometricResult.Authenticated) {
            val now = clock.nowMillis()
            val proof =
                Proof(
                    argumentsSha256 = ApprovalProofVerifier.argumentsSha256(pending.argumentsJson),
                    expiresAtMillis = now + validityMillis,
                )
            synchronized(lock) {
                proofs.values.removeAll { it.expiresAtMillis <= now }
                proofs[Key(agentId, pending.approvalId)] = proof
            }
        }
        return result
    }

    override fun consumeBiometricProof(
        agentId: String,
        approvalId: String,
        argumentsSha256: String,
    ): Boolean {
        // Removed on any attempt: a proof is good for one look, matching or not.
        val proof = synchronized(lock) { proofs.remove(Key(agentId, approvalId)) } ?: return false
        return proof.argumentsSha256 == argumentsSha256 && clock.nowMillis() < proof.expiresAtMillis
    }

    public companion object {
        /** How long a passed prompt stays good for its approval: 30 seconds. */
        public const val DEFAULT_VALIDITY_MILLIS: Long = 30_000L
    }
}
