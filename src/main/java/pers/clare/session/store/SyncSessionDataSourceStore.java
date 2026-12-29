package pers.clare.session.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.util.StringUtils;
import pers.clare.session.configuration.SyncSessionProperties;
import pers.clare.session.exception.SyncSessionException;
import pers.clare.session.function.ConnectionConsumer;
import pers.clare.session.service.SyncSession;
import pers.clare.session.service.SyncSessionId;
import pers.clare.session.util.DataSourceSchemaUtil;
import pers.clare.session.util.JsonUtil;

import javax.sql.DataSource;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

@Slf4j
public class SyncSessionDataSourceStore<T extends SyncSession> implements SyncSessionStore<T>, InitializingBean {

    private static final int PURGE_BATCH_SIZE = 1000;

    private final ObjectMapper om = JsonUtil.create();

    @Setter(onMethod_ = {@Autowired})
    private DefaultListableBeanFactory beanFactory;

    private DataSource dataSource;

    @Setter(onMethod_ = {@Autowired})
    private SyncSessionProperties properties;

    private Class<T> sessionClass;

    private SQL sql;

    @Override
    public void afterPropertiesSet() {
        this.sessionClass = (Class<T>) properties.getClazz();

        String beanName = properties.getDs().getBeanName();
        if (StringUtils.hasLength(beanName)) {
            dataSource = beanFactory.getBean(beanName, DataSource.class);
        } else {
            dataSource = beanFactory.getBean(DataSource.class);
        }

        this.sql = new SQL(properties.getDs().getTableName());
        initSchema();
    }

    protected void initSchema() {
        try {
            DataSourceSchemaUtil.init(dataSource, properties.getDs().getTableName());
        } catch (Exception e) {
            log.warn(e.getMessage());
        }
    }

    @Override
    public T newInstance() throws NoSuchMethodException, InvocationTargetException, InstantiationException, IllegalAccessException {
        return sessionClass.getConstructor().newInstance();
    }

    public T find(String id, Long time) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.find)) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                // A case-insensitive column also matches other spellings of the ID, which events would not reach.
                if (rs.next() && id.equals(rs.getString(6))) {
                    long maxInactiveInterval = rs.getLong(2);
                    long lastAccessTime = rs.getLong(3);
                    if (lastAccessTime + maxInactiveInterval > time) {
                        T session = decodeAttributes(rs.getString(5));
                        if (session == null) return null;
                        session.setId(id);
                        session.setCreateTime(rs.getLong(1));
                        session.setMaxInactiveInterval(maxInactiveInterval);
                        session.setLastAccessTime(lastAccessTime);
                        session.setLastUpdateAccessTime(lastAccessTime);
                        session.setUsername(rs.getString(4));
                        session.setAsUpdated();
                        return session;
                    }
                }
                return null;
            }
        } catch (SQLException e) {
            throw new SyncSessionException(e);
        }
    }

    public void insert(T session) {
        String attributes = encodeAttributes(session);
        commit(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql.insert)) {
                ps.setString(1, session.getId());
                ps.setLong(2, session.getCreateTime());
                ps.setLong(3, session.getMaxInactiveInterval());
                ps.setLong(4, session.getLastAccessTime());
                ps.setString(5, session.getUsername());
                ps.setString(6, attributes);
                return ps.executeUpdate();
            }
        });
    }

    public int update(T session) {
        String attributes = encodeAttributes(session);
        return commit(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql.update)) {
                long lastAccessTime = session.getLastAccessTime();
                ps.setLong(1, lastAccessTime);
                ps.setLong(2, lastAccessTime);
                ps.setLong(3, session.getMaxInactiveInterval());
                ps.setString(4, session.getUsername());
                ps.setString(5, attributes);
                ps.setString(6, session.getId());
                return ps.executeUpdate();
            }
        });
    }

    @Override
    public Collection<SyncSessionId> findAllByUsername(String username) {
        if (!StringUtils.hasLength(username)) return List.of();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.findAllByUsername)) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                List<SyncSessionId> ids = new ArrayList<>();
                while (rs.next()) {
                    ids.add(new SyncSessionId(rs.getString(1), rs.getString(2)));
                }
                return ids;
            }
        } catch (SQLException e) {
            throw new SyncSessionException(e);
        }
    }

    public int delete(String id) {
        return commit(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql.delete)) {
                ps.setString(1, id);
                return ps.executeUpdate();
            }
        });
    }

    public int[] updateLastAccessTime(List<T> list) {
        int[] counts = new int[list.size()];
        Integer configBatchSize = properties.getDs().getUpdateBatchSize();
        int batchSize = configBatchSize == null || configBatchSize < 1 ? 1000 : configBatchSize;
        for (int i = 0; i < list.size(); i += batchSize) {
            var subList = list.subList(i, Math.min(i + batchSize, list.size()));
            int[] batchCounts = doUpdateLastAccessTime(subList);
            System.arraycopy(batchCounts, 0, counts, i, batchCounts.length);
        }
        return counts;
    }

    private int[] doUpdateLastAccessTime(List<T> list) {
        // Sessions may be accessed while this runs, so remember what was actually written.
        long[] accessTimes = new long[list.size()];
        int[] counts = transaction(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql.updateLastAccessTime)) {
                for (int i = 0; i < accessTimes.length; i++) {
                    T session = list.get(i);
                    accessTimes[i] = session.getLastAccessTime();
                    ps.setLong(1, accessTimes[i]);
                    ps.setLong(2, accessTimes[i]);
                    ps.setString(3, session.getId());
                    ps.addBatch();
                }
                return executeBatch(ps);
            }
        });
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] > 0 || counts[i] == Statement.SUCCESS_NO_INFO) {
                list.get(i).setLastUpdateAccessTime(accessTimes[i]);
            }
        }
        return counts;
    }

    private static int[] executeBatch(PreparedStatement ps) throws SQLException {
        int[] results = ps.executeBatch();
        for (int result : results) {
            if (result == Statement.EXECUTE_FAILED) {
                throw new SQLException("A statement of the batch failed.");
            }
        }
        return results;
    }

    /**
     * No index covers the condition. A single delete scans the whole table and, on MySQL, locks every row it
     * reads, so logins and updates wait for it. Finding the IDs first takes no locks.
     */
    @Override
    public int deleteAllInvalidate(Long time) {
        if (time == null) return 0;
        int count = 0;
        while (true) {
            List<String> ids = findInvalidate(time);
            int deleted = ids.isEmpty() ? 0 : deleteInvalidate(ids, time);
            count += deleted;
            // Deleting none of them means that another node got there first.
            if (ids.size() < PURGE_BATCH_SIZE || deleted == 0) return count;
        }
    }

    private List<String> findInvalidate(long time) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql.findAllInvalidate)) {
            ps.setMaxRows(PURGE_BATCH_SIZE);
            ps.setLong(1, time);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> ids = new ArrayList<>();
                while (rs.next()) {
                    ids.add(rs.getString(1));
                }
                // Same lock order on all nodes.
                Collections.sort(ids);
                return ids;
            }
        } catch (SQLException e) {
            throw new SyncSessionException(e);
        }
    }

    private int deleteInvalidate(List<String> ids, long time) {
        int[] counts = transaction(conn -> {
            // Checks the time again, since a session may have been used after it was found.
            try (PreparedStatement ps = conn.prepareStatement(sql.deleteInvalidate)) {
                for (String id : ids) {
                    ps.setString(1, id);
                    ps.setLong(2, time);
                    ps.addBatch();
                }
                return executeBatch(ps);
            }
        });
        int deleted = 0;
        for (int count : counts) {
            deleted += count == Statement.SUCCESS_NO_INFO ? 1 : count;
        }
        return deleted;
    }

    private <R> R commit(ConnectionConsumer<R> consumer) {
        boolean originValue = true;
        Connection conn = null;
        try {
            conn = dataSource.getConnection();
            originValue = conn.getAutoCommit();
            conn.setAutoCommit(true);
            return consumer.accept(conn);
        } catch (SQLException e) {
            // Nothing to roll back with auto-commit, and some drivers reject the call.
            throw new SyncSessionException(e);
        } finally {
            release(conn, originValue);
        }
    }

    private <R> R transaction(ConnectionConsumer<R> consumer) {
        boolean originValue = true;
        Connection conn = null;
        try {
            conn = dataSource.getConnection();
            originValue = conn.getAutoCommit();
            conn.setAutoCommit(false);
            R result = consumer.accept(conn);
            conn.commit();
            return result;
        } catch (SQLException e) {
            if (conn != null) {
                try {
                    conn.rollback();
                } catch (SQLException ex) {
                    log.error(e.getMessage(), ex);
                }
            }
            throw new SyncSessionException(e);
        } finally {
            release(conn, originValue);
        }
    }

    private void release(Connection conn, boolean autoCommit) {
        if (conn == null) return;
        // Close even if restoring fails, or the pool never gets the connection back.
        try (conn) {
            conn.setAutoCommit(autoCommit);
        } catch (SQLException e) {
            log.error(e.getMessage(), e);
        }
    }

    private String encodeAttributes(T session) {
        try {
            return om.writeValueAsString(session);
        } catch (JsonProcessingException e) {
            throw new SyncSessionException(e);
        }
    }

    /**
     * Returns null if the attributes do not fit the session class, for example after an upgrade changed a field.
     * Every request looks up its session, so throwing would fail all of them, including the login.
     */
    private T decodeAttributes(String json) {
        try {
            return om.readValue(json, sessionClass);
        } catch (IOException | IllegalArgumentException e) {
            log.error("Ignored a stored session that cannot be read as {}: {}", sessionClass.getName(), e.getMessage());
            return null;
        }
    }
}
