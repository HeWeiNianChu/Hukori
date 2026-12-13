importPackage(android.provider);
importPackage(android.content);

var resolver = context.getContentResolver();

// 获取所有Global设置项
function getAllGlobalSettings() {
    var settings = '';
    var globalCursor = resolver.query(Settings.Global.CONTENT_URI, null, null, null, null);
    if (globalCursor) {
        while (globalCursor.moveToNext()) {
            var name = globalCursor.getString(globalCursor.getColumnIndex("name")); // 获取设置项名
            var value = globalCursor.getString(globalCursor.getColumnIndex("value")); // 获取设置项值
            settings += "Global&" + name + " = " + value + "\n"; // 格式化输出
        }
        globalCursor.close();
    }
    return settings;
}

// 获取所有Secure设置项
function getAllSecureSettings() {
    var settings = '';
    var secureCursor = resolver.query(Settings.Secure.CONTENT_URI, null, null, null, null);
    if (secureCursor) {
        while (secureCursor.moveToNext()) {
            var name = secureCursor.getString(secureCursor.getColumnIndex("name")); // 获取设置项名
            var value = secureCursor.getString(secureCursor.getColumnIndex("value")); // 获取设置项值
            settings += "Secure&" + name + " = " + value + "\n"; // 格式化输出
        }
        secureCursor.close();
    }
    return settings;
}

// 获取所有System设置项
function getAllSystemSettings() {
    var settings = '';
    var systemCursor = resolver.query(Settings.System.CONTENT_URI, null, null, null, null);
    if (systemCursor) {
        while (systemCursor.moveToNext()) {
            var name = systemCursor.getString(systemCursor.getColumnIndex("name")); // 获取设置项名
            var value = systemCursor.getString(systemCursor.getColumnIndex("value")); // 获取设置项值
            settings += "System&" + name + " = " + value + "\n"; // 格式化输出
        }
        systemCursor.close();
    }
    return settings;
}

// 获取所有设置项
var globalSettings = getAllGlobalSettings();
var secureSettings = getAllSecureSettings();
var systemSettings = getAllSystemSettings();

// 打印结果
"==== Secure Settings ====\n" + secureSettings+"==== Global Settings ====\n" + globalSettings+"==== Global Settings ====\n" + systemSettings;