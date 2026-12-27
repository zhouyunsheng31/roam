package app.roam.pocket;

/**
 * Policy for PRoot's --link2symlink flag.
 *
 * Existing environments always keep --link2symlink (they may contain emulated
 * hardlinks created by that extension; a host hardlink probe passing does not
 * make changing their semantics safe). Only environments freshly created by
 * this build may record "off" after a successful native-hardlink probe, and
 * even then a failed probe on a later start falls back to --link2symlink.
 */
public final class Link2SymlinkPolicy {
    public static final String MARKER_NAME = "link2symlink.mode";

    private Link2SymlinkPolicy() {}

    public static boolean useLink2Symlink(boolean existingRootfs, String markerText,
                                          boolean nativeHardlinksWork) {
        if (existingRootfs) {
            boolean markedOff = markerText != null && "off".equals(markerText.trim());
            return !(markedOff && nativeHardlinksWork);
        }
        return !nativeHardlinksWork;
    }

    public static String markerText(boolean useLink2Symlink) {
        return useLink2Symlink ? "on\n" : "off\n";
    }
}
