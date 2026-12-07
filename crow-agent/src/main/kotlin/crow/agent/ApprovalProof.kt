package crow.agent

import java.security.MessageDigest

/**
 * Checks that the person really confirmed a biometric-required approval in this process
 * (`RAVEN-R7.md` §5).
 *
 * An approval decision is a plain inbox entry, so it can be written by anything that can write the
 * app's files, and it outlives the process. A call with [ToolCallSafety.requiresBiometrics] runs
 * only after [AgentRunner] consumes a proof here when it absorbs the decision: a proof minted when
 * the person passed the biometric or screen-lock prompt, kept only in memory, used at most once and
 * bound to the exact call. A decision without one (forged, replayed, or left in the inbox by a
 * process that died after the prompt) never runs the tool: the run asks again.
 */
public fun interface ApprovalProofVerifier {
    /**
     * Consumes the proof for [approvalId] of [agentId] when it exists, hasn't expired, and was
     * minted for arguments hashing to [argumentsSha256] ([argumentsSha256] of the approval's
     * `argumentsJson`). Returns `true` at most once per proof.
     */
    public fun consumeBiometricProof(
        agentId: String,
        approvalId: String,
        argumentsSha256: String,
    ): Boolean

    public companion object {
        /**
         * Lowercase hex SHA-256 of [argumentsJson]'s UTF-8 bytes: what a proof binds to, so the
         * gate that mints it and the runner that consumes it hash the same way.
         */
        public fun argumentsSha256(argumentsJson: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(argumentsJson.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
