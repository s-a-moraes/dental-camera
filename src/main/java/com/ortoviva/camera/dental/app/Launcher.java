package com.ortoviva.camera.dental.app;

import java.util.ArrayList;
import java.util.List;

public final class Launcher {

    private Launcher() { }

    public static void main(String[] args) {
        List<String> filtered = new ArrayList<>(args.length);
        boolean gui = true; // default: GUI mode
        for (String a : args) {
            if (a.equals("--http")) {
                gui = false;
            } else if (!a.equals("--gui")) { // --gui also accepted for backwards compat
                filtered.add(a);
            }
        }
        if (gui) {
            DentalCameraFxApp.main(filtered.toArray(new String[0]));
        } else {
            SupercameraNode.main(filtered.toArray(new String[0]));
        }
    }
}
