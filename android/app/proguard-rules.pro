# ZedLink uses platform networking and JSON APIs; no reflection keep rules are required.

# Readable crash reports in GlitchTip without uploading a mapping file: keep the app's own
# class and member names plus file/line numbers (third-party code is still shrunk and obfuscated).
-keepnames class dev.zedlink.app.** { *; }
-keepattributes SourceFile,LineNumberTable
