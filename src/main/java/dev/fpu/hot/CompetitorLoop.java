package dev.fpu.hot;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BinaryOperator;
import java.util.function.Function;
import java.util.function.Predicate;

/** A sequential fold. The vanilla reducer may change either villager's memory. */
public final class CompetitorLoop {
    public static <A,B> B scan(List<A> nearby, Predicate<A> other, Function<A,B> cast,
                               Predicate<B> alive, Predicate<B> sameSite, B owner, BinaryOperator<B> choose) {
        if (nearby.getClass() != ArrayList.class)
            return nearby.stream().filter(other).map(cast).filter(alive).filter(sameSite).reduce(owner, choose);
        B winner = owner;
        // The audited vanilla predicates and reducer never mutate the nearby list.
        // Do not skip duplicates, defer a memory change or reuse a previous result.
        for (int i = 0, n = nearby.size(); i < n; i++) {
            A entry = nearby.get(i);
            if (!other.test(entry)) continue;
            B candidate = cast.apply(entry);
            if (alive.test(candidate) && sameSite.test(candidate)) winner = choose.apply(winner, candidate);
        }
        return winner;
    }
    private CompetitorLoop() {}
}
