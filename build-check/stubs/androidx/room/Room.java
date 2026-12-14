package androidx.room;
import androidx.room.migration.Migration;
public final class Room {
    private Room() { }
    public static <T extends RoomDatabase> Builder<T> databaseBuilder(
            android.content.Context context, Class<T> klass, String name) {
        return new Builder<>();
    }
    public static class Builder<T extends RoomDatabase> {
        public Builder<T> addMigrations(Migration... migrations) { return this; }
        public Builder<T> allowMainThreadQueries() { return this; }
        public Builder<T> fallbackToDestructiveMigration() { return this; }
        public T build() { return null; }
    }
}