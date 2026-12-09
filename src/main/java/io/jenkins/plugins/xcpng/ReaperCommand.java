package io.jenkins.plugins.xcpng;

import edu.umd.cs.findbugs.annotations.NonNull;

/**
 * The {@code tools/reaper.py} command the banners and log lines tell an administrator to run (#394).
 *
 * <p>Built in one place so every copy runs as shown. The script has no shebang and is stored without the executable
 * bit, so it is invoked through {@code python3}, as its own usage lines do. The cloud name is single-quoted for a
 * POSIX shell and passed as {@code --cloud=}, so a space, a quote or text that looks like an option stays part of
 * the name instead of becoming another argument.
 */
final class ReaperCommand {

    private ReaperCommand() {}

    /** A dry run limited to {@code cloud}, followed by {@code flags} as given. */
    @NonNull
    static String forCloud(@NonNull String cloud, @NonNull String... flags) {
        StringBuilder command = new StringBuilder("python3 tools/reaper.py --cloud=").append(quote(cloud));
        for (String flag : flags) {
            command.append(' ').append(flag);
        }
        return command.toString();
    }

    /** {@code s} as one POSIX shell word: single-quoted, with each single quote closed, escaped and reopened. */
    @NonNull
    static String quote(@NonNull String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
