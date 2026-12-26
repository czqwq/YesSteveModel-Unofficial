package com.fox.ysmu.client.gui.button;

import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.List;

public final class FlatSliderCheck {

    private FlatSliderCheck() {}

    public static void verify() {
        var updates = new ArrayList<Float>();
        // A 100px track beginning at x=14. LaPluma declares 0 .. -180 for its left forearm.
        var reverse = new FlatSlider(0, 10, 0, 108, "Rx", 0, -180, 1, 0, (slider, value) -> updates.add(value));
        if (reverse.knobOffset() != 0 || !reverse.mousePressed(null, 39, 5)
            || reverse.getValue() != -45 || reverse.knobOffset() != 25)
            throw new AssertionError("Reversed range must keep the knob under the press");
        reverse.mouseDragged(null, 114, 5);
        if (reverse.getValue() != -180 || reverse.knobOffset() != 100 || !updates.isEmpty())
            throw new AssertionError("Reversed drag must reach the right endpoint without submitting");
        reverse.mouseReleased(114, 5);
        reverse.setValue(30);
        if (!updates.equals(List.of(-180f)) || reverse.knobOffset() != 0)
            throw new AssertionError("Release submits once and projection refresh only clamps the knob");

        var continuous = new FlatSlider(0, 10, 0, 108, "Scale", 0, 1, 0, 0.25f, null);
        var expected = new DecimalFormat("#.##");
        if (continuous.knobOffset() != 25 || !continuous.displayString.equals("Scale: " + expected.format(0.25)))
            throw new AssertionError("Continuous ranges must display fractional values");
        continuous.setValue(0.375f);
        if (continuous.getValue() != 0.375f || !continuous.displayString.equals("Scale: " + expected.format(0.375)))
            throw new AssertionError("Only the displayed number is rounded to two decimal places");
        var fixed = new FlatSlider(0, 10, 0, 108, "Scale", 2, 2, 0.1f, 2, null);
        if (fixed.knobOffset() != 0 || !fixed.displayString.equals("Scale: " + expected.format(2)))
            throw new AssertionError("A fixed range has a stable origin and no forced decimal places");
    }
}
