package software.bernie.geckolib3.core.processor;

public class PointData {

    public float rotationValueX;
    public float rotationValueY;
    public float rotationValueZ;

    /** Reset the rotation accumulator before blending a new pose. */
    public void reset() {
        this.rotationValueX = 0f;
        this.rotationValueY = 0f;
        this.rotationValueZ = 0f;
    }
}
