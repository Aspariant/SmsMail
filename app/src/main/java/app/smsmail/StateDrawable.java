package app.smsmail;

import android.graphics.drawable.Drawable;
import android.util.StateSet;

/**
 * Base for the app's state-aware drawables. Android 4.x calls setState(null) when a
 * CompoundButton takes its button drawable. The SDK marks the parameter non-null, so a
 * Kotlin override would throw; this Java class passes the empty state on instead.
 */
public abstract class StateDrawable extends Drawable {
    @Override
    protected final boolean onStateChange(int[] state) {
        return onState(state != null ? state : StateSet.WILD_CARD);
    }

    /** Called with the new state, never null. */
    protected boolean onState(int[] state) {
        return false;
    }
}
