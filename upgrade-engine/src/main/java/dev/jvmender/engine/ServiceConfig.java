package dev.jvmender.engine;

import dev.jvmender.core.Analysis.Failure;
import dev.jvmender.core.Plan.Change;

import java.util.List;
import java.util.regex.Pattern;

import static dev.jvmender.engine.MigrationEngine.*;

final class ServiceConfig {
    private static final String OLD = "server.max-http-header-size";
    private static final String NEW = "server.max-http-request-header-size";
    private static final Pattern KEY = Pattern.compile("\\s*(server\\.max-http-(?:request-)?header-size)(?=[\\s:=]|$)");
    private static final Pattern FROM = Pattern.compile("(?i)\\s*FROM\\s+(\\S+)(?:\\s+AS\\s+\\S+)?\\s*");
    private static final Pattern LINE = Pattern.compile("(?m)^[^\\r\\n]*");

    private ServiceConfig() {}

    static List<Edit> edits(String source, Change change, boolean properties) throws Failure {
        if (properties) {
            require(change.kind().equals("configKey") && change.locator().equals(OLD)
                    && change.before().equals(OLD) && change.after().equals(NEW));
        } else {
            require(change.kind().equals("runtime") && change.locator().equals("FROM")
                    && change.before().equals("eclipse-temurin:8-jre") && change.after().equals("eclipse-temurin:17-jre"));
        }

        var lines = LINE.matcher(source);
        boolean continued = false;
        Edit edit = null;
        int line = 0;
        while (lines.find()) {
            line++;
            String text = lines.group();
            if (properties) {
                if (!continued && text.stripLeading().matches("[#!].*")) continue;
                boolean skip = continued;
                int end = text.length();
                while (end > 0 && text.charAt(end - 1) == '\\') end--;
                continued = (text.length() - end) % 2 != 0;
                if (skip) continue;
                var key = KEY.matcher(text);
                if (!key.lookingAt()) continue;
                // An existing new key or a second old key makes the effective setting ambiguous.
                require(edit == null && line == change.line());
                edit = new Edit(lines.start() + key.start(1), key.group(1), NEW);
            } else if (text.strip().matches("(?i)FROM\\s+.*")) {
                // Only the last FROM controls the runtime image.
                require(line <= change.line());
                if (line == change.line()) {
                    var image = FROM.matcher(text);
                    require(image.matches() && (image.group(1).equals(change.before()) || image.group(1).equals(change.after())));
                    edit = new Edit(lines.start() + image.start(1), image.group(1), change.after());
                }
            }
        }
        require(edit != null);
        return List.of(edit);
    }
}
