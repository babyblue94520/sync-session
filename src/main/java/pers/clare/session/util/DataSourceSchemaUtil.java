package pers.clare.session.util;

import lombok.experimental.UtilityClass;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.lang.NonNull;
import pers.clare.session.store.SQL;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

@UtilityClass
public class DataSourceSchemaUtil {

    public static void init(@NonNull DataSource dataSource, String tableName) throws SQLException, IOException {
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator();
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData databaseMetaData = connection.getMetaData();
            ClassPathResource resource = new ClassPathResource("schema/" + databaseMetaData.getDatabaseProductName() + ".sql");
            String sql;
            try (InputStream in = resource.getInputStream()) {
                sql = SQL.get(new String(in.readAllBytes(), StandardCharsets.UTF_8), tableName);
            }

            populator.addScript(new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
            populator.setContinueOnError(true);
            populator.populate(connection);
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
        }
    }
}
