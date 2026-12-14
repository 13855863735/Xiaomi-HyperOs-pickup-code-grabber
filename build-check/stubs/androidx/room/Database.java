package androidx.room;
public @interface Database {
    Class<?>[] entities() default {};
    int version();
    boolean exportSchema() default true;
}