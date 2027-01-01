package net.wigle.wigleandroid.model.api;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.gson.Gson;

import org.junit.Test;

public class UserProfileTest {
    private static UserProfile parse(final String json) {
        return new Gson().fromJson(json, UserProfile.class);
    }

    @Test
    public void donateYesAllowsCommercialUse() {
        final UserProfile profile = parse("{\"userid\":\"someone\",\"donate\":\"Y\",\"success\":true}");
        assertEquals("someone", profile.getUserid());
        assertTrue(profile.isCommercialAllowed());
    }

    @Test
    public void anythingElseDoesNot() {
        assertFalse(parse("{\"userid\":\"someone\",\"donate\":\"N\"}").isCommercialAllowed());
        assertFalse(parse("{\"userid\":\"someone\",\"donate\":null}").isCommercialAllowed());
        assertFalse(parse("{\"userid\":\"someone\"}").isCommercialAllowed());
    }
}
