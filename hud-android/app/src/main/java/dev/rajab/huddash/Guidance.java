package dev.rajab.huddash;

/** Turn instructions and when to speak them. No Android types. */
final class Guidance {
    private int step = -1;
    /** 0 nothing said for this step, 1 "continue for" said, 2 "in X" said, 3 final prompt said. */
    private int stage;

    /** Short instruction without the street, e.g. "Turn left", "Take exit 2". */
    static String action(Route.Step s) {
        String mod = s.modifier == null ? "" : s.modifier;
        switch (s.type) {
            case "arrive":
                return "Arrive";
            case "roundabout":
            case "rotary":
                return s.exit > 0 ? "Take exit " + s.exit : "Enter the roundabout";
            case "exit roundabout":
            case "exit rotary":
                return "Exit the roundabout";
            case "fork":
                return mod.contains("left") ? "Keep left" : mod.contains("right") ? "Keep right" : "Keep straight";
            case "merge":
                return "Merge";
            case "on ramp":
                return "Take the ramp" + side(mod);
            case "off ramp":
                return "Take the exit" + side(mod);
            default:
                if (mod.equals("uturn")) return "Make a U-turn";
                if (mod.isEmpty() || mod.equals("straight")) return "Continue";
                return (s.type.equals("continue") || s.type.equals("new name") ? "Keep " : "Turn ") + mod;
        }
    }

    private static String side(String mod) {
        return mod.contains("left") ? " on the left" : mod.contains("right") ? " on the right" : "";
    }

    /** Full sentence, e.g. "Turn left onto High Street", "At the roundabout, take exit 2". */
    static String sentence(Route.Step s) {
        String a = action(s);
        if (s.type.equals("arrive")) return "You have arrived";
        if ((s.type.equals("roundabout") || s.type.equals("rotary")) && s.exit > 0) {
            a = "At the roundabout, take exit " + s.exit;
        }
        return s.name.isEmpty() ? a : a + " onto " + s.name;
    }

    private static String lower(String s) {
        return s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    /** Distance at which the final prompt is spoken, for speed in m/s. */
    static double nearDistance(double speed) {
        return Math.max(60, (Double.isNaN(speed) ? 0 : speed) * 7);
    }

    /** Distance for the "In X, ..." prompt. */
    static double farDistance(double speed) {
        return Math.max(400, (Double.isNaN(speed) ? 0 : speed) * 30);
    }

    /** Text to speak now, or null. Call on every position update. */
    String update(Route r, Route.Progress p, double speed) {
        if (p.next != step) {
            step = p.next;
            stage = 0;
        }
        Route.Step s = r.steps.get(p.next);
        double near = nearDistance(speed), far = farDistance(speed);
        if (s.type.equals("arrive")) {
            // "You have arrived" itself comes from Navigator when it ends navigation.
            if (stage < 2 && p.toNext <= far && p.toNext > near) {
                stage = 2;
                return "In " + Route.speakDistance(p.toNext) + ", you will arrive";
            }
            return null;
        }
        if (stage < 3 && p.toNext <= near) {
            stage = 3;
            String then = "";
            if (p.next + 1 < r.steps.size()) {
                Route.Step after = r.steps.get(p.next + 1);
                if (after.along - s.along < 120) then = ", then " + lower(after.type.equals("arrive") ? "arrive" : action(after));
            }
            return sentence(s) + then;
        }
        if (stage < 2 && p.toNext <= far && p.toNext > near * 1.6) {
            stage = 2;
            return "In " + Route.speakDistance(p.toNext) + ", " + lower(sentence(s));
        }
        if (stage < 1 && p.toNext > far) {
            stage = 1;
            return "Continue for " + Route.speakDistance(p.toNext);
        }
        return null;
    }

    void reset() {
        step = -1;
        stage = 0;
    }
}
