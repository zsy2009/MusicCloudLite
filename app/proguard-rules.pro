# MusicCloudLite 使用原生 View + org.json + Media3。
# Media3 自带 consumer rules；这里只保留异常栈行号，方便排查播放问题。
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep XML-inflated custom view constructors.
-keep class org.musiccloud.lite.SquareFrameLayout { public <init>(...); }
