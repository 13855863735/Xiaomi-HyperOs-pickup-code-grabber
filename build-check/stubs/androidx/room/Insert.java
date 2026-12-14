package androidx.room;
public @interface Insert {
    int onConflict() default 3;
}