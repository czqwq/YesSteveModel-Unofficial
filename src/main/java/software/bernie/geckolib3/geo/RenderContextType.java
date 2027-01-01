package software.bernie.geckolib3.geo;

public enum RenderContextType {

    LEVEL(0),
    IRIS_SHADOW(1),
    GUI(2);

    private final int id;

    RenderContextType(int id) {
        this.id = id;
    }

    public int id() {
        return id;
    }
}
