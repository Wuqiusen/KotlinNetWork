# Retrofit 通过反射读取接口方法的泛型返回类型，NetResult 的签名必须保留
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*
-keep,allowobfuscation,allowshrinking class com.huson.network.result.NetResult
-keep,allowobfuscation,allowshrinking class com.huson.network.result.NetResult$*

# Gson 通过反射创建并填充 PageData
-keep class com.huson.network.result.PageData {
    <init>(...);
    <fields>;
}

# 拦截器通过反射读取接口上的 @NoAuth、@Domain、@Timeout、@Retry，注解及其参数都要保留
-keep @interface com.huson.network.auth.NoAuth
-keep @interface com.huson.network.annotation.** { *; }
