package pers.clare.session.store;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import pers.clare.session.configuration.SyncSessionProperties;
import pers.clare.test.session.TokenSession;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class SyncSessionStateFlagsTest {

    @Test
    void flagsAreFalseWhenSessionIsLoadedFromDatabase() throws Exception {
        long now = System.currentTimeMillis();
        SyncSessionDataSourceStore<TokenSession> store = createStore(createDataSource("sync-session-flags"));

        TokenSession session = new TokenSession();
        session.setId("db-session");
        session.setCreateTime(now);
        session.setMaxInactiveInterval(60_000L);
        session.setLastAccessTime(now);
        session.setUsername("clare");
        session.setCsrfToken("token");
        session.setAsNew();

        store.insert(session);

        TokenSession loaded = store.find(session.getId(), now);

        assertNotNull(loaded);
        assertFalse(loaded.isNew());
        assertFalse(loaded.isChanged());
        assertEquals(loaded.getLastAccessTime(), loaded.getLastUpdateAccessTime());
    }

    @Test
    void readsSessionAttributesWrittenBySyncSession3() throws Exception {
        long now = System.currentTimeMillis();
        DriverManagerDataSource dataSource = createDataSource("sync-session-boot3");
        SyncSessionDataSourceStore<TokenSession> store = createStore(dataSource);

        // This payload was serialized by sync-session 3.0.0 with Jackson 2.14.1.
        new JdbcTemplate(dataSource).update("""
                insert into test_session_flags
                    (id, create_time, max_inactive_interval, last_access_time, username, attributes)
                values (?, ?, ?, ?, ?, ?)
                """, "boot3-session", now, 60_000L, now, "legacy-user", "{\"csrfToken\":\"legacy-token\"}");

        TokenSession loaded = store.find("boot3-session", now);

        assertNotNull(loaded);
        assertEquals("legacy-user", loaded.getUsername());
        assertEquals("legacy-token", loaded.getCsrfToken());
    }

    @Test
    void flagsAreFalseWhenSessionIsDeserialized() throws Exception {
        TokenSession session = new TokenSession();
        session.setId("serialized-session");
        session.setUsername("clare");
        session.setCsrfToken("token");
        session.setAsNew();

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ObjectOutputStream objectOutputStream = new ObjectOutputStream(output)) {
            objectOutputStream.writeObject(session);
        }

        TokenSession restored;
        try (ObjectInputStream objectInputStream = new ObjectInputStream(
                new ByteArrayInputStream(output.toByteArray()))) {
            restored = (TokenSession) objectInputStream.readObject();
        }

        assertFalse(restored.isNew());
        assertFalse(restored.isChanged());
    }

    private DriverManagerDataSource createDataSource(String databaseName) {
        return new DriverManagerDataSource(
                "jdbc:h2:mem:" + databaseName + ";MODE=MYSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=FALSE",
                "sa",
                ""
        );
    }

    private SyncSessionDataSourceStore<TokenSession> createStore(DriverManagerDataSource dataSource) throws Exception {
        SyncSessionProperties properties = new SyncSessionProperties();
        properties.setClazz(TokenSession.class);
        properties.getDs().setTableName("test_session_flags");

        DefaultListableBeanFactory beanFactory = new DefaultListableBeanFactory();
        beanFactory.registerSingleton("dataSource", dataSource);

        SyncSessionDataSourceStore<TokenSession> store = new SyncSessionDataSourceStore<>();
        store.setProperties(properties);
        store.setBeanFactory(beanFactory);
        store.afterPropertiesSet();
        return store;
    }
}
