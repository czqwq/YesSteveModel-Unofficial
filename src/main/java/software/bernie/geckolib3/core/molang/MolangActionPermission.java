package software.bernie.geckolib3.core.molang;

/** Per-evaluation permission for externally observable MoLang actions. */
public final class MolangActionPermission implements AutoCloseable {

    private static final ThreadLocal<Boolean> CURRENT = ThreadLocal.withInitial(() -> true);
    private final Boolean previous;

    private MolangActionPermission(boolean allowed) {
        previous = CURRENT.get();
        CURRENT.set(previous && allowed);
    }

    public static MolangActionPermission push(boolean allowed) {
        return new MolangActionPermission(allowed);
    }

    public static boolean isAllowed() {
        return CURRENT.get();
    }

    @Override
    public void close() {
        CURRENT.set(previous);
    }
}
