package pers.clare.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS;

@TestInstance(PER_CLASS)
public class RequestMetadataResolverTest {

    static {
        RequestMetadataResolver.setDefaultLocale(Locale.forLanguageTag("zh-TW"));
        RequestMetadataResolver.addSupportLocale(Locale.ENGLISH, Locale.TRADITIONAL_CHINESE, Locale.SIMPLIFIED_CHINESE);
        RequestMetadataResolver.addMappingLocale("zh", Locale.forLanguageTag("zh-TW"));
    }

    void localeEquals(Locale locale, String language) {
        Locale locale2 = RequestMetadataResolver.getLocale(language);
        assertEquals(locale.toLanguageTag(), locale2.toLanguageTag());
    }

    @Test
    void getLocale() {
        localeEquals(Locale.forLanguageTag("en"), "en,zh;q=0.9,fas;q=0.5,*;q=1");
        localeEquals(Locale.forLanguageTag("zh-CN"), "zh-CN;q=0.9,fas;q=0.5");
        localeEquals(Locale.forLanguageTag("zh-TW"), "zh-CN;q=0.9,fas;q=0.5,*;q=1");
        localeEquals(Locale.forLanguageTag("zh-TW"), "zh;q=0.9,fas;q=0.5,en;q=0.3");
        localeEquals(Locale.forLanguageTag("zh-TW"), "en;q=0.9,fas;q=0.5,*;q=1");
        localeEquals(Locale.forLanguageTag("en"), "zh-TW;q=0.9,fas;q=0.5,en;q=1");

        RequestMetadataResolver.removeSupportLocale(Locale.ENGLISH, Locale.TRADITIONAL_CHINESE, Locale.SIMPLIFIED_CHINESE);
        RequestMetadataResolver.addSupportLocale(Locale.forLanguageTag("fas"));
        localeEquals(Locale.forLanguageTag("fas"), "zh-TW;q=0.9,fas;q=0.5,en;q=1");
    }

    @Test
    void ipHeadersAreCheckedInTheOrderTheyWereAdded() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Real-IP", "4.4.4.4");
        request.addHeader("Proxy-Client-IP", "2.2.2.2");
        assertEquals("2.2.2.2", RequestMetadataResolver.getClientIp(request));
        request.addHeader("X-Forwarded-For", "1.1.1.1");
        assertEquals("1.1.1.1", RequestMetadataResolver.getClientIp(request));
    }

    @Test
    void ipHeaderNamesIgnoreCase() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("9.9.9.9");
        request.addHeader("X-Real-IP", "4.4.4.4");
        try {
            RequestMetadataResolver.removeIpHeader("x-real-ip");
            assertEquals("9.9.9.9", RequestMetadataResolver.getClientIp(request));
        } finally {
            RequestMetadataResolver.addIpHeader("X-Real-IP");
        }
    }

    @Test
    void getFirstIpSkipsUnusableValues() {
        assertEquals("1.2.3.4", RequestMetadataResolver.getFirstIp("1.2.3.4, 5.6.7.8"));
        assertEquals("1.2.3.4", RequestMetadataResolver.getFirstIp("unknown, 1.2.3.4"));
        assertEquals("1.2.3.4", RequestMetadataResolver.getFirstIp(" , 1.2.3.4"));
        assertNull(RequestMetadataResolver.getFirstIp("unknown"));
        assertNull(RequestMetadataResolver.getFirstIp(","));
    }
}
