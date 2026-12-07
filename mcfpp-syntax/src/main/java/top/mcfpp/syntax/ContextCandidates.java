package top.mcfpp.syntax;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/** Matches sources from the nearest lexical layer, treating aliases of a source as one candidate. */
public final class ContextCandidates {
    private ContextCandidates() {}

    public static <T> List<T> nearest(List<? extends List<T>> outerToInner, Predicate<T> accepts,
                                      Function<T, ?> source) {
        for (var layer : outerToInner.reversed()) {
            var identities = new HashSet<>();
            var matches = new ArrayList<T>();
            for (T candidate : layer) {
                if (accepts.test(candidate) && identities.add(source.apply(candidate))) matches.add(candidate);
            }
            if (!matches.isEmpty()) return matches;
        }
        return List.of();
    }
}
