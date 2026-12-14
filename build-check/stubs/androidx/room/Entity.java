package androidx.room;
public @interface Entity {
    String tableName() default "";
    Index[] indices() default {};
    String[] primaryKeys() default {};
    boolean inheritSuperIndices() default false;
}