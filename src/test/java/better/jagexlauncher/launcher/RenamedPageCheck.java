package better.jagexlauncher.launcher;

import com.google.javascript.jscomp.parsing.parser.IdentifierToken;
import com.google.javascript.jscomp.parsing.parser.Parser;
import com.google.javascript.jscomp.parsing.parser.SourceFile;
import com.google.javascript.jscomp.parsing.parser.trees.FunctionDeclarationTree;
import com.google.javascript.jscomp.parsing.parser.trees.ParseTree;
import com.google.javascript.jscomp.parsing.parser.trees.ParseTreeType;
import com.google.javascript.jscomp.parsing.parser.trees.PropertyNameAssignmentTree;
import com.google.javascript.jscomp.parsing.parser.util.ErrorReporter;
import com.google.javascript.jscomp.parsing.parser.util.SourcePosition;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import better.jagexlauncher.launcher.core.Config;
import better.jagexlauncher.launcher.core.Datastore;
import better.jagexlauncher.launcher.core.PatchOps;
import better.jagexlauncher.launcher.core.Rule;
import better.jagexlauncher.launcher.core.RuleEngine;
import better.jagexlauncher.launcher.core.RulesRepository;

/**
 * Tests the engine's rules on pages in which every short name is another one, as Jagex's build tool can do with each version.
 * It must make no difference whether the names change before or after the rules: a rule that depends on a short name, or inserts
 * the wrong one, gives another page.
 *
 * Usage: RenamedPageCheck <launcher>
 */
public final class RenamedPageCheck {

    /** Names are at most this long in Jagex's builds. */
    private static final int SHORT = 4;

    private RenamedPageCheck() {}

    public static void main(String[] args) throws Exception {
        Map<String, byte[]> files = Datastore.readZip(Datastore.decryptZip(
            Datastore.splitBlob(Files.readAllBytes(PatchOps.launcher(args[0])))));
        String page = new String(files.get(Datastore.findBundle(files)), StandardCharsets.UTF_8);
        List<Rule> rules = RulesRepository.loadDefault();
        Map<String, String> vars = RulesRepository.vars("exampleclient", "ExampleClient", Config.load());

        String patched = apply(page, rules, vars);
        TreeMap<Integer, Name> before = names(page);
        TreeMap<Integer, Name> after = names(patched);
        System.out.println("renamedPageCheck: " + before.size() + " places with a short name");
        if (before.size() < 1000) {
            throw new IllegalStateException("too few names for a useful test");
        }
        // Longer names, and names with a $, which is special in patterns.
        for (String ending : List.of("Q", "$")) {
            while (endsAnyWith(before, ending)) {
                ending += ending.charAt(0);
            }
            String expected = rename(patched, after, ending);
            String actual;
            try {
                actual = apply(rename(page, before, ending), rules, vars);
            } catch (Exception e) {
                throw new IllegalStateException("with " + ending + " after every short name, the rules do not fit: " + e.getMessage(), e);
            }
            int at = Arrays.mismatch(expected.toCharArray(), actual.toCharArray());
            if (at >= 0) {
                throw new IllegalStateException("with " + ending + " after every short name, the rules insert something else:\n  "
                    + around(actual, at) + "\n  instead of\n  " + around(expected, at));
            }
            System.out.println("  [ ok ] " + ending + " after every short name");
        }
        System.out.println("renamedPageCheck: OK");
    }

    private static String apply(String page, List<Rule> rules, Map<String, String> vars) {
        return RuleEngine.apply(page, rules, vars, new StringBuilder(), new ArrayList<>());
    }

    private static String around(String text, int at) {
        return text.substring(Math.max(0, at - 60), Math.min(text.length(), at + 60));
    }

    private static boolean endsAnyWith(Map<Integer, Name> names, String ending) {
        return names.values().stream().anyMatch(n -> n.text.endsWith(ending));
    }

    private static String rename(String page, TreeMap<Integer, Name> names, String ending) {
        StringBuilder out = new StringBuilder(page.length() + names.size() * 2);
        int from = 0;
        for (Map.Entry<Integer, Name> e : names.entrySet()) {
            Name name = e.getValue();
            // {a} means {a: a}, and the first is a field.
            out.append(page, from, e.getKey()).append(name.shorthand ? name.text + ":" : "").append(name.text).append(ending);
            from = e.getKey() + name.text.length();
        }
        return out.append(page, from, page.length()).toString();
    }

    /**
     * Every place with a short name of a variable, function or class, not of a field. Those of the browser, such as {@code URL},
     * are in it too: the page is only compared, not run. Also shows that the page is valid JavaScript.
     *
     * <p>This uses the parser inside Closure Compiler, because the compiler itself forgets where something is in a long line.
     */
    private static TreeMap<Integer, Name> names(String page) throws IllegalAccessException {
        ParseTree program = new Parser(new Parser.Config(Parser.Config.Mode.ES8_OR_GREATER, true), new ErrorReporter() {
            @Override
            protected void reportError(SourcePosition at, String message) {
                throw new IllegalStateException("the page is not valid: " + message + ": " + around(page, at.offset));
            }

            @Override
            protected void reportWarning(SourcePosition at, String message) {}
        }, new SourceFile("page.js", page)).parseProgram();
        TreeMap<Integer, Name> found = new TreeMap<>();
        Map<Class<?>, Field[]> fields = new HashMap<>();
        Set<ParseTree> shorthands = new HashSet<>();
        Deque<ParseTree> todo = new ArrayDeque<>(List.of(program));
        while (!todo.isEmpty()) {
            ParseTree tree = todo.pop();
            switch (tree.type) {
                case IDENTIFIER_EXPRESSION:
                    add(found, tree.asIdentifierExpression().identifierToken, shorthands.contains(tree));
                    break;
                case CLASS_DECLARATION:
                    add(found, tree.asClassDeclaration().name, false);
                    break;
                case FUNCTION_DECLARATION:
                    FunctionDeclarationTree function = tree.asFunctionDeclaration();
                    if (function.kind != FunctionDeclarationTree.Kind.MEMBER) {
                        add(found, function.name, false);
                    }
                    break;
                case PROPERTY_NAME_ASSIGNMENT: // {a}
                    PropertyNameAssignmentTree property = tree.asPropertyNameAssignment();
                    if (property.value == null) {
                        add(found, property.name.asIdentifier(), true);
                    }
                    break;
                default:
            }
            for (Field field : fields.computeIfAbsent(tree.getClass(), Class::getFields)) {
                Object value = field.get(tree);
                for (Object child : value instanceof Iterable ? (Iterable<?>) value : Arrays.asList(value)) {
                    if (child instanceof ParseTree) {
                        todo.push((ParseTree) child);
                    }
                }
            }
            if (tree.type == ParseTreeType.OBJECT_PATTERN) { // {a = 1}
                for (ParseTree field : tree.asObjectPattern().fields) {
                    if (field.type == ParseTreeType.DEFAULT_PARAMETER) {
                        shorthands.add(field.asDefaultParameter().lhs);
                    }
                }
            }
        }
        return found;
    }

    private static void add(Map<Integer, Name> found, IdentifierToken token, boolean shorthand) {
        if (token != null && token.getValue().length() <= SHORT) {
            found.put(token.location.start.offset, new Name(token.getValue(), shorthand));
        }
    }

    private static final class Name {
        final String text;
        final boolean shorthand;

        Name(String text, boolean shorthand) {
            this.text = text;
            this.shorthand = shorthand;
        }
    }
}
