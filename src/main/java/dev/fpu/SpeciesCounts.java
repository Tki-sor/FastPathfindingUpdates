package dev.fpu;

/** Optional counts for a single measured update. Do not retain game objects. */
final class SpeciesCounts {
    private static final class Row {
        final Class<?> mob, navigation;
        int checks, planned, hits;
        Row next;
        Row(Class<?> mob, Class<?> navigation) {
            this.mob = mob;
            this.navigation = navigation;
        }
    }
    private Row head;

    void check(Class<?> mob, Class<?> navigation, boolean planned, boolean hit) {
        Row row = head, previous = null;
        while (row != null && (row.mob != mob || row.navigation != navigation)) {
            previous = row;
            row = row.next;
        }
        if (row == null) {
            row = new Row(mob,navigation);
            if (previous == null) head = row;
            else previous.next = row;
        }
        row.checks++;
        if (planned) row.planned++;
        if (hit) row.hits++;
    }

    // Leave the fully qualified runtime name intact for remapped namespaces.
    private static void name(StringBuilder out, Class<?> type) {
        String name = type.getName();
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            out.append(ch == '.' || Character.isJavaIdentifierPart(ch) ? ch : '_');
        }
    }

    @Override public String toString() {
        StringBuilder out = new StringBuilder();
        for (Row r = head; r != null; r = r.next) {
            if (out.length() > 0) out.append(' ');
            name(out,r.mob);
            out.append('@');
            name(out,r.navigation);
            out.append('=').append(r.checks).append('/').append(r.planned).append('/').append(r.hits);
        }
        return out.toString();
    }
}
