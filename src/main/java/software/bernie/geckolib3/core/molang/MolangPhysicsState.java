package software.bernie.geckolib3.core.molang;

import java.util.HashMap;
import java.util.Map;

/** One manager per animation timeline. See EntityAnimation.java:160-167, ModelBuiltins.java:110-185. */
public final class MolangPhysicsState {

    private static final float PI = (float) Math.PI;
    private final Map<Integer, IPhysics> values = new HashMap<>();
    private float lastRenderTicks;

    public void update(float renderTicks) {
        if (lastRenderTicks > 0) {
            if (renderTicks > lastRenderTicks) {
                float interval = (renderTicks - lastRenderTicks) / 20F;
                lastRenderTicks = renderTicks;
                for (IPhysics value : values.values()) value.update(interval);
            }
        } else {
            lastRenderTicks = renderTicks;
        }
    }

    // Both functions use the same string id. The first call chooses the equation for this installation.
    public float sample(int key, float input, boolean first, float a, float b, float c) {
        if (key == MolangStringPool.EMPTY_ID) return 0;
        IPhysics current = values.get(key);
        if (current == null) {
            values.put(key, first ? new FirstOrder(input, a) : new SecondOrder(input, a, b, c));
            return input;
        }
        current.setArgs(input, a, b, c);
        return current.getValue();
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private interface IPhysics {

        void update(float timeStep);

        void setArgs(float input, float a, float b, float c);

        float getValue();
    }

    private static final class FirstOrder implements IPhysics {

        private float input;
        private float response;
        private float lastSimulation = 0;

        public FirstOrder(float input, float response) {
            this.input = input;
            this.response = response;
        }

        @Override
        public void update(float timeStep) {
            lastSimulation = (1 - timeStep / response) * lastSimulation + timeStep / response * input;
        }

        @Override
        public void setArgs(float arg0, float arg1, float arg2, float arg3) {
            this.input = arg0;
            this.response = arg1;
        }

        @Override
        public float getValue() {
            return lastSimulation;
        }
    }

    private static final class SecondOrder implements IPhysics {

        private float inputFunction = 0;
        private float lastSimulation = 0;
        private float lastSimulationDot = 0;
        private float arg0;
        private float arg1;
        private float arg2;
        private float arg3;

        public SecondOrder(float input, float frequency, float coefficient, float response) {
            this.arg0 = input;
            this.arg1 = clamp(frequency, 0, 5);
            this.arg2 = clamp(coefficient, 0, 1);
            this.arg3 = response;
        }

        @Override
        public void update(float timeStep) {
            float input = arg0;
            float frequency = clamp(arg1, 0, 5);
            float coefficient = clamp(arg2, 0, 1);
            float response = arg3;

            float k1 = coefficient / PI / frequency;
            float k2 = 1 / (2 * PI * frequency) / (2 * PI * frequency);
            float k3 = response * coefficient / 2 / PI / frequency;

            float inputFunctionDot = (input - this.inputFunction) / timeStep;
            this.inputFunction = input;

            float maxTimeStep = (float) Math.sqrt(4 * k2 + k1 * k1) - k1;
            int cycleTime = (int) Math.ceil(timeStep / maxTimeStep);
            timeStep = timeStep / cycleTime;

            var lastSimulationDot = this.lastSimulationDot;
            var lastSimulation = this.lastSimulation;
            for (; cycleTime > 0; cycleTime--) {
                lastSimulation = lastSimulation + timeStep * lastSimulationDot;
                lastSimulationDot = lastSimulationDot
                    + timeStep * (k3 * inputFunctionDot + input - lastSimulation - k1 * lastSimulationDot) / k2;
            }
            this.lastSimulation = lastSimulation;
            this.lastSimulationDot = lastSimulationDot;
        }

        @Override
        public void setArgs(float arg0, float arg1, float arg2, float arg3) {
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.arg2 = arg2;
            this.arg3 = arg3;
        }

        @Override
        public float getValue() {
            return lastSimulation;
        }
    }
}
