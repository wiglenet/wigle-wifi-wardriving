package net.wigle.wigleandroid.model.api;

import androidx.annotation.Keep;

/**
 * The parts of the WiGLE user profile response used by the app
 */
@Keep
public class UserProfile {
    private static final String DONATE_YES = "Y";

    private String userid;
    private String donate;

    public String getUserid() {
        return userid;
    }

    /**
     * @return true if the account currently permits commercial use of its data. Unanswered counts as no.
     */
    public boolean isCommercialAllowed() {
        return DONATE_YES.equals(donate);
    }
}
