# App 自己的数据类要给 Gson 反射用，需要自行保留（框架只保留了自己的 NetResult、PageData）
-keep class com.huson.network.sample.UserInfo { *; }
-keep class com.huson.network.sample.PlanItem { *; }
-keep class com.huson.network.sample.VehicleDetail { *; }
-keep class com.huson.network.sample.TaskPage { *; }
-keep class com.huson.network.sample.LoginResult { *; }
-keep class com.huson.network.sample.TokenBean { *; }
