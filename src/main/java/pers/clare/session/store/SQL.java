package pers.clare.session.store;

import java.util.regex.Pattern;

public class SQL {
    private static final Pattern TableNamePattern = Pattern.compile("\\{tableName\\}");

    public final String find;
    public final String findAllByUsername;
    public final String findAllInvalidate;
    public final String deleteInvalidate;
    public final String insert;
    public final String update;
    public final String delete;
    public final String updateLastAccessTime;

    public SQL(String table) {
        // Nodes write independently, so an older access time must not replace a newer one.
        String keepLatestAccessTime = "last_access_time=case when last_access_time>? then last_access_time else ? end";

        find = "select create_time,max_inactive_interval,last_access_time,username,attributes,id from " + table + " where id = ?";
        findAllByUsername = "select id,username from " + table + " where username=?";

        insert = "insert into " + table + "(id,create_time,max_inactive_interval,last_access_time,username,attributes) values(?,?,?,?,?,?)";

        update = "update " + table + " set " + keepLatestAccessTime + ",max_inactive_interval=?,username=?,attributes=? where id=?";
        updateLastAccessTime = "update " + table + " set " + keepLatestAccessTime + " where id=?";

        delete = "delete from " + table + " where id=?";

        String expired = "last_access_time < ? - max_inactive_interval";
        findAllInvalidate = "select id from " + table + " where " + expired;
        deleteInvalidate = "delete from " + table + " where id=? and " + expired;

    }

    public static String get(String sql, String tableName) {
        return TableNamePattern.matcher(sql).replaceAll(tableName);
    }

}
