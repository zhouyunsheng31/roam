import app.roam.pocket.HomeSeeder;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Host CLI wrapper around the production HomeSeeder for upgrade evidence. */
public final class SeedHomeCli {
    public static void main(String[] args) {
        if (args.length < 3) {
            System.err.println("usage: SeedHomeCli <rootfsDir> <homeDir> <archiveSha256> [previousBundled...]");
            System.exit(2);
        }
        File rootfs = new File(args[0]);
        File home = new File(args[1]);
        String sha = args[2];
        List<String> previous = new ArrayList<String>();
        for (int i = 3; i < args.length; i++) previous.add(args[i]);
        HomeSeeder.Result r = HomeSeeder.seed(rootfs, home, sha, previous);
        System.out.println("copied=" + r.copied);
        System.out.println("needsCopy=" + r.needsCopy);
        System.out.println("bundled=" + String.join(",", r.bundled));
        System.out.println("removed=" + String.join(",", r.removed));
    }
}
