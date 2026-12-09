package pers.clare.session;

import org.junit.jupiter.api.TestInstance;
import pers.clare.urlrequest.URLRequest;
import pers.clare.urlrequest.URLResponse;

import java.net.CookieManager;
import java.net.HttpCookie;

import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@TestInstance(PER_CLASS)
class SessionCookieTransportTest extends AbstractSingleNodeTransportTest {

    private CookieManager cookieManager;

    @Override
    protected String[] extraArgs() {
        return new String[0];
    }

    @Override
    protected void resetClientState() {
        cookieManager = new CookieManager();
    }

    @Override
    protected URLRequest<String> applySession(URLRequest<String> request) {
        return request.cookieManager(cookieManager);
    }

    @Override
    protected void captureSession(URLResponse<String> response) {
    }

    @Override
    protected String receivedSessionId() {
        return cookieManager.getCookieStore().getCookies().stream()
                .filter(cookie -> "SSESSIONID".equalsIgnoreCase(cookie.getName()))
                .map(HttpCookie::getValue)
                .findFirst()
                .orElse(null);
    }
}
