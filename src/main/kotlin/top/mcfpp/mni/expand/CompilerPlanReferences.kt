package top.mcfpp.mni.expand

import top.mcfpp.analysis.PathSegment
import top.mcfpp.core.lang.ref.ReferenceMetadata

internal fun <K> joinReferenceTrees(left: Map<K, ReferenceMetadata>, right: Map<K, ReferenceMetadata>): Map<K, ReferenceMetadata> =
    (left.keys + right.keys).associateWith { key ->
        val first = left[key]
        val second = right[key]
        if (first != null && second != null) first.join(second) else (first ?: second!!).invalidated()
    }

internal fun projectReferences(tree: Map<List<PathSegment>, ReferenceMetadata>, part: PathSegment): Map<List<PathSegment>, ReferenceMetadata> {
    val projected = linkedMapOf<List<PathSegment>, ReferenceMetadata>()
    tree.forEach { (path, metadata) ->
        val first = path.firstOrNull() ?: return@forEach
        if (first == part || first == PathSegment.UnknownIndex || part == PathSegment.UnknownIndex) {
            val rest = path.drop(1)
            projected[rest] = projected[rest]?.join(metadata) ?: metadata
        }
    }
    return projected
}

internal fun dropListHeadReferences(tree: Map<List<PathSegment>, ReferenceMetadata>): Map<List<PathSegment>, ReferenceMetadata> =
    buildMap {
        tree.forEach { (path, metadata) ->
            val index = path.firstOrNull() as? PathSegment.Index
            when {
                index == null -> put(path, metadata)
                index.index > 0 -> put(listOf(PathSegment.Index(index.index - 1)) + path.drop(1), metadata)
            }
        }
    }
