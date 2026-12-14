package androidx.room;
public @interface ColumnInfo {
    String name() default "";
    boolean index() default false;
}