package better.jagexlauncher.launcher.core;

import java.util.List;
import java.util.Map;

/**
 * One rule of a ruleset: what to find in the launcher's page and what to do there. {@link RuleEngine}
 * applies it. When a launcher update moves something, only the ruleset has to change.
 *
 * <p>Field semantics (placeholder keys per {@code RulesRepository.vars}):
 * <ul>
 *   <li>{@code id} — unique rule name, used in logs and postAssert failures.</li>
 *   <li>{@code marker} — idempotency guard: the rule is SKIPPED (logged, never fatal) when the
 *       bundle already contains this text after placeholder substitution. {@code null} = never skip.</li>
 *   <li>{@code pattern} — Java regex, placeholders substituted before compiling. {@code null} when
 *       {@code atEnd} (the position is the bundle end, not a match).</li>
 *   <li>{@code match} — {@code first} | {@code last} | {@code all}. Without it the pattern must match exactly once,
 *       except with {@code clone}, which looks for the first match that fits.</li>
 *   <li>{@code requireUnique} — the pattern must match EXACTLY ONCE; a miss or duplicate is fatal.</li>
 *   <li>{@code optional} — no match is a SKIP, not fatal.</li>
 *   <li>{@code feature} — what the user loses without this rule, such as {@code adding accounts}. When a rule with a
 *       feature does not fit, all rules of that feature are left out and the others are applied. Only for rules that
 *       the plugin is safe without.</li>
 *   <li>{@code needs} — field names of the launcher that the inserted code uses, such as {@code accountId}. A rule can
 *       still fit while such a field got another name; then its code would quietly do the wrong thing.</li>
 *   <li>{@code op} — {@code insert-after} | {@code insert-before} | {@code replace} |
 *       {@code append-to-group} (match:all only) | {@code clone} (balanced-brace entry clone).</li>
 *   <li>{@code template} — inserted/replacement text; placeholders + {@code $1…$n} group refs.
 *       Overridden by {@code snippet} when both are set.</li>
 *   <li>{@code snippet} — resource path (resolved like {@link Snippets}: override dir first, then
 *       classpath) whose text IS the template; makes the injected JS hot-fixable like the anchors.</li>
 *   <li>{@code tokens} — {@code %%NAME%%} token name → snippet resource; filled (via
 *       {@link Snippets#fill}) BEFORE placeholder substitution.</li>
 *   <li>{@code suffix} — literal text appended to the resolved template before filling.</li>
 *   <li>{@code captures} — ordered named captures resolved against the bundle BEFORE the rule's
 *       own pattern/template; available as {@code {{name}}} in templates/snippets. Each has a {@code name} and a
 *       {@code pattern}, of which {@code group} (default 1) is the value. An {@code optional}
 *       capture that misses contributes the literal string {@code null}. With {@code "kind": "fnBefore"} it has a
 *       {@code literal} instead of a pattern: the value is the async function declared closest before that text.</li>
 *   <li>{@code afterChar} — insert-after: scan forward from the match start to the first
 *       occurrence of this char and insert AFTER it (e.g. after the {@code ;} that ends a
 *       statement).</li>
 *   <li>{@code regionFrom} / {@code regionBalanced} — extend the replacement region: from the
 *       match start, find {@code regionFrom}, then its first {@code \{} runs to the matching close
 *       brace ({@link Balanced}); {@code replace} swaps the whole region, such as a
 *       function body.</li>
 *   <li>{@code atEnd} — position at the bundle end instead of a pattern match; with
 *       {@code beforeLast}, insert before the LAST occurrence of that literal (e.g.
 *       {@code //# sourceMappingURL=}).</li>
 *   <li>{@code requireCount} — match:all rules: exact match count required.</li>
 *   <li>{@code rename} — clone op: literal {@code [from, to]} replacements applied to the clone.</li>
 *   <li>{@code appendIfAbsent} / {@code appendGuard} — clone op: append text before the clone's
 *       closing brace when {@code appendGuard} is absent from it.</li>
 *   <li>{@code valueStartsWith} / {@code valueContains} — clone op: scan filters; the clone's
 *       balanced value (from the match's first {@code \{} to its close) must satisfy both. The
 *       engine loops matches and takes the first that passes.</li>
 *   <li>{@code postAssert} — re-matched after the whole ruleset applied; a miss is FATAL.</li>
 * </ul>
 *
 * <p>A ruleset can also have {@code names}, beside {@code rules}: captures that all its rules can use, each with
 * several ways to find it. See {@link Names}.
 */
public final class Rule {

    /** One named capture: a regex group, or a {@code fnBefore} derivation. */
    public static final class Capture {
        public final String name;
        public final String pattern;   // null for kind=fnBefore
        public final int group;        // default 1
        public final boolean optional; // miss -> literal "null"
        public final String kind;      // null | "fnBefore"
        public final String literal;   // fnBefore: the stable string anchor

        public Capture(String name, String pattern, Integer group, boolean optional,
                       String kind, String literal) {
            this.name = name;
            this.pattern = pattern;
            this.group = group == null ? 1 : group;
            this.optional = optional;
            this.kind = kind;
            this.literal = literal;
        }
    }

    public final String id;
    public final String marker;
    public final String pattern;
    public final String match;
    public final boolean requireUnique;
    public final boolean optional;
    public final String op;
    public final String template;
    public final String snippet;
    public final Map<String, String> tokens;
    public final String suffix;
    public final List<Capture> captures;
    public final String afterChar;
    public final String regionFrom;
    public final boolean regionBalanced;
    public final boolean atEnd;
    public final String beforeLast;
    public final Integer requireCount;
    public final List<String[]> rename;
    public final String appendIfAbsent;
    public final String appendGuard;
    public final String valueStartsWith;
    public final String valueContains;
    public final String postAssert;
    /** What the plugin loses when this rule does not fit; null when it cannot do without. See {@link RuleEngine}. */
    public final String feature;
    /** Field names of the launcher that the inserted code uses. When one is not in the page, the rule does not fit. */
    public final List<String> needs;
    /** The names of the ruleset that this rule is in. */
    final List<Names.Name> names;

    private Rule(Builder b) {
        this.id = b.id;
        this.marker = b.marker;
        this.pattern = b.pattern;
        this.match = b.match == null ? "first" : b.match;
        // Without "match" a rule does not say which one it wants, so there may be only one.
        this.requireUnique = b.requireUnique || (b.match == null && b.pattern != null && !"clone".equals(b.op));
        this.optional = b.optional;
        this.op = b.op;
        this.template = b.template;
        this.snippet = b.snippet;
        this.tokens = b.tokens;
        this.suffix = b.suffix;
        this.captures = b.captures;
        this.afterChar = b.afterChar;
        this.regionFrom = b.regionFrom;
        this.regionBalanced = b.regionBalanced;
        this.atEnd = b.atEnd;
        this.beforeLast = b.beforeLast;
        this.requireCount = b.requireCount;
        this.rename = b.rename;
        this.appendIfAbsent = b.appendIfAbsent;
        this.appendGuard = b.appendGuard;
        this.valueStartsWith = b.valueStartsWith;
        this.valueContains = b.valueContains;
        this.postAssert = b.postAssert;
        this.feature = b.feature;
        this.needs = b.needs;
        this.names = b.names;
    }

    /** Fluent builder; {@code RulesRepository.parseRules} is the only caller. */
    public static final class Builder {
        private String id, marker, pattern, match, op, template, snippet, suffix;
        private String afterChar, regionFrom, beforeLast, appendIfAbsent, appendGuard;
        private String valueStartsWith, valueContains, postAssert, feature;
        private List<String> needs = List.of();
        private List<Names.Name> names = List.of();
        private Map<String, String> tokens;
        private List<Capture> captures;
        private List<String[]> rename;
        private boolean requireUnique, optional, regionBalanced, atEnd;
        private Integer requireCount;

        public Builder id(String v) { id = v; return this; }
        public Builder marker(String v) { marker = v; return this; }
        public Builder pattern(String v) { pattern = v; return this; }
        public Builder match(String v) { match = v; return this; }
        public Builder requireUnique(boolean v) { requireUnique = v; return this; }
        public Builder optional(boolean v) { optional = v; return this; }
        public Builder op(String v) { op = v; return this; }
        public Builder template(String v) { template = v; return this; }
        public Builder snippet(String v) { snippet = v; return this; }
        public Builder tokens(Map<String, String> v) { tokens = v; return this; }
        public Builder suffix(String v) { suffix = v; return this; }
        public Builder captures(List<Capture> v) { captures = v; return this; }
        public Builder afterChar(String v) { afterChar = v; return this; }
        public Builder regionFrom(String v) { regionFrom = v; return this; }
        public Builder regionBalanced(boolean v) { regionBalanced = v; return this; }
        public Builder atEnd(boolean v) { atEnd = v; return this; }
        public Builder beforeLast(String v) { beforeLast = v; return this; }
        public Builder requireCount(Integer v) { requireCount = v; return this; }
        public Builder rename(List<String[]> v) { rename = v; return this; }
        public Builder appendIfAbsent(String v) { appendIfAbsent = v; return this; }
        public Builder appendGuard(String v) { appendGuard = v; return this; }
        public Builder valueStartsWith(String v) { valueStartsWith = v; return this; }
        public Builder valueContains(String v) { valueContains = v; return this; }
        public Builder postAssert(String v) { postAssert = v; return this; }
        public Builder feature(String v) { feature = v; return this; }
        public Builder needs(List<String> v) { needs = v; return this; }
        Builder names(List<Names.Name> v) { names = v; return this; }
        public Rule build() { return new Rule(this); }
    }
}
