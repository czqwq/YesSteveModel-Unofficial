package software.bernie.geckolib3.core.molang;

// import java.io.Serial;

public class MolangException extends Exception {
    // @Serial
    // private static final long serialVersionUID = 1470247726869768015L;

    /** The recovering model frontend has source coordinates. Ordinary mclib failures have no span. */
    public final int segmentIndex;
    public final int sourceOffset;

    public MolangException(String message) {
        this(message, -1, -1);
    }

    public MolangException(String message, int segmentIndex, int sourceOffset) {
        super(message);
        this.segmentIndex = segmentIndex;
        this.sourceOffset = sourceOffset;
    }

    /** A recovered model statement has an UNSET node. Ordinary parse failures do not imply replacement. */
    public static final class RecoveredStatement extends MolangException {

        public RecoveredStatement(String message, int segmentIndex, int sourceOffset) {
            super(message, segmentIndex, sourceOffset);
        }
    }

    /**
     * With the cause attached. The parser's outer catch sites used to wrap without it, so a failure surfaced as
     * "Couldn't parse '&lt;the whole expression&gt;' expression!" and the reason the parser actually disliked -
     * an unknown operator, an unknown function, a bad argument list - was discarded before anyone could read it.
     */
    public MolangException(String message, Throwable cause) {
        super(message, cause);
        segmentIndex = -1;
        sourceOffset = -1;
    }
}
