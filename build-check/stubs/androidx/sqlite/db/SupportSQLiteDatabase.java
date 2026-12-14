package androidx.sqlite.db;
public interface SupportSQLiteDatabase {
    void execSQL(String sql);
    void execSQL(String sql, Object[] bindArgs);
}