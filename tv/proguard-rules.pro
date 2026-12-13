# Keep our own classes (services, receivers, activities are also kept by the manifest).
-keep class kg.pult.** { *; }
# Small HTTP server library
-keep class fi.iki.elonen.** { *; }
-dontwarn fi.iki.elonen.**
-dontwarn javax.annotation.**
