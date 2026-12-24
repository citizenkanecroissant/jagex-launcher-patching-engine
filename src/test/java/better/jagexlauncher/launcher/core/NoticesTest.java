package better.jagexlauncher.launcher.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The notification must use the minified names of the launcher build it is added to. */
class NoticesTest {

    private static final String PAGE = "x=T({name:\"ui\",reducers:{_pushToastNotification:(e,t)=>{}}}),OVe=()=>{const"
        + " %1$s=ge(Dz),%2$s=za(),%3$s=Rt();return y.jsx(DG,{children:y.jsx(tf,{\"data-testid\":"
        + "\"toast-notification-manager\",sx:{zIndex:3},children:[...%1$s].reverse().map(r=>y.jsx(Ol,{level:r.type,"
        + "children:%3$s(r.text.localisedTextKeyReference,{...r.text.interpolations})},r.id))})})};";

    @Test
    void takesTheNamesFromThePage() {
        for (Object[] names : new Object[][] {{"e", "t", "n"}, {"$a", "$$", "_1"}}) {
            String page = notices("A \"$1\" {{b}}").addTo(String.format(PAGE, names));
            assertTrue(page.contains("const " + names[0] + "=ge(Dz)," + names[1] + "=za()," + names[2]
                + "=Rt();/*plugin-notice*/window.pluginNotices||("), page);
            assertTrue(page.contains("=>" + names[1] + "({type:\"ui/_pushToastNotification\""), page);
            assertTrue(page.contains("children:r.text.plain??" + names[2] + "(r.text.localisedTextKeyReference,{..."), page);
            assertTrue(page.contains("A \\\"\\u00241\\\" "), page);
        }
    }

    @Test
    void skipsAPageItDoesNotKnow() {
        String other = String.format(PAGE, "e", "t", "n").replace("toast-notification-manager", "toasts");
        assertEquals(other, notices("text").addTo(other));
    }

    private static Notices notices(String text) {
        Notices notices = new Notices();
        notices.add(text);
        return notices;
    }
}
