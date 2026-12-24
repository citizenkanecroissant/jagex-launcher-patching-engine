package better.jagexlauncher.launcher.core;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Something a plugin has to know from the user before it can be installed, such as a file. The installer asks it in the
 * words of the plugin and does not know what the answer is for. See {@link ComponentProvider#questions()}.
 */
public final class Question {

    public enum Kind {
        /** An existing file. The engine keeps a copy, and the plugin gets the path of that copy. */
        FILE,
        /** An existing folder. */
        FOLDER,
        TEXT,
        /** The answer is "yes" or "no". */
        YES_NO,
        /** One of {@link #options}. */
        CHOICE
    }

    /** Names the answer. Must never change: the answers are used again after an update. */
    public final String key;
    public final Kind kind;
    public final String text;
    public final boolean required;
    /** The choices, or the extensions a file can have, such as "jar". */
    public final List<String> options;
    /** What is filled in at first. */
    public final String initial;

    private Question(String key, Kind kind, String text, boolean required, List<String> options, String initial) {
        if (!key.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("not a correct key for a question: " + key);
        }
        this.key = key;
        this.kind = kind;
        this.text = text;
        this.required = required;
        this.options = options;
        this.initial = initial;
    }

    public static Question file(String key, String text, String... extensions) {
        return new Question(key, Kind.FILE, text, true, List.of(extensions), "");
    }

    public static Question folder(String key, String text) {
        return new Question(key, Kind.FOLDER, text, true, List.of(), "");
    }

    public static Question text(String key, String text, String initial) {
        return new Question(key, Kind.TEXT, text, true, List.of(), initial);
    }

    public static Question yesNo(String key, String text, boolean initial) {
        return new Question(key, Kind.YES_NO, text, true, List.of(), initial ? "yes" : "no");
    }

    /** The first choice is chosen at first. */
    public static Question choice(String key, String text, String... choices) {
        return new Question(key, Kind.CHOICE, text, true, List.of(choices), choices[0]);
    }

    /** The same question, which the user can leave empty. */
    public Question optional() {
        return new Question(key, kind, text, false, options, initial);
    }

    /** What is wrong with {@code answer}, or null. */
    String problemWith(String answer) {
        if (answer.isEmpty()) {
            return required ? "Not filled in: " + text : null;
        }
        if (kind == Kind.FILE || kind == Kind.FOLDER) {
            try {
                Path.of(answer);
            } catch (InvalidPathException e) {
                return "This is not a path: " + answer;
            }
        }
        switch (kind) {
            case FILE:
                return !options.isEmpty() && !options.contains(extensionOf(answer))
                    ? "This must be a file that ends in ." + String.join(" or .", options) + ": " + answer
                    : Files.isRegularFile(Path.of(answer)) ? null : "This file does not exist: " + answer;
            case FOLDER:
                return Files.isDirectory(Path.of(answer)) ? null : "This folder does not exist: " + answer;
            case YES_NO:
                return List.of("yes", "no").contains(answer) ? null : "Answer yes or no: " + text;
            case CHOICE:
                return options.contains(answer) ? null : "This is not one of the choices: " + answer;
            default:
                return null;
        }
    }

    /** Windows' "Copy as path" puts quotes around a path. */
    String tidy(String answer) {
        return (kind == Kind.FILE || kind == Kind.FOLDER) && answer.length() > 2 && answer.startsWith("\"") && answer.endsWith("\"")
            ? answer.substring(1, answer.length() - 1) : answer;
    }

    static String extensionOf(String file) {
        String name = Path.of(file).getFileName().toString();
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }
}
