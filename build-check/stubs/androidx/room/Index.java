package androidx.room;
public @interface Index {
    String[] value() default {};
    String name() default "";
    boolean unique() default false;
}