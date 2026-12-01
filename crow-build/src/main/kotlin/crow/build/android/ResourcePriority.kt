package crow.build.android

import crow.build.resolve.ResolvedArtifact

/**
 * Orders [artifacts] for resource linking, lowest priority first: every library after the libraries
 * it depends on, so a library's resources override its dependencies' when both define one (AGP
 * merges resources in this order; `media3-session` redefines resources of `androidx.media`, which
 * it depends on). Libraries with no dependency path between them keep name order. Pass the whole
 * resolved graph: a path between two AARs may run through plain JARs.
 */
internal fun resourcePriorityOrder(artifacts: List<ResolvedArtifact>): List<ResolvedArtifact> {
    val byGa = artifacts.associateBy { it.ga }
    val ordered = ArrayList<ResolvedArtifact>(artifacts.size)
    val entered = HashSet<String>()

    fun visit(artifact: ResolvedArtifact) {
        if (!entered.add(artifact.ga)) return // done, or a cycle: the first visit decides
        for (dep in artifact.dependencies.sorted()) {
            byGa[dep.substringBeforeLast(':')]?.let(::visit)
        }
        ordered += artifact
    }

    for (artifact in artifacts.sortedBy { it.ga }) visit(artifact)
    return ordered
}
