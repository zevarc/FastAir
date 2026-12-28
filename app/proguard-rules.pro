-allowaccessmodification
-repackageclasses 'o'
# Project specific rules. Release also uses proguard-android-optimize.txt (R8 full mode).
# Keep only app custom views that are instantiated from XML layout class names.
-keep class com.mob.lee.fastair.view.** {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keep class com.mob.lee.fastair.view.ContentMenuRecyclerView$RecyclerviewContentMenuInfo {
    *;
}
# Parcelable CREATOR fields are accessed by reflection by the framework.
-keep class com.mob.lee.fastair.** implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}
# Coroutines internal metadata/fields expected by the library.
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
