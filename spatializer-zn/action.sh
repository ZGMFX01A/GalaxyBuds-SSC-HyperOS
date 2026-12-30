#!/system/bin/sh
status=/data/user_de/0/com.android.bluetooth/files/ssc_status.json
echo '小米 17 Ultra SSC 控制台'
echo '当前蓝牙编码器：'
codec=$(dumpsys bluetooth_manager | grep -E 'Current Codec:|mCodecConfig:' | tail -n 2)
echo "${codec:-未检测到协商信息}"
echo 'CodecInjector 状态摘要：'
if [ -r "$status" ]; then
    grep -oE '"(active|codec_name|codec_type|sample_rate|bits_per_sample|bitrate_bps|quality_mode|spatial_enabled)"[[:space:]]*:[[:space:]]*("[^"]*"|[0-9]+)' "$status" || echo '未读到有效字段'
else
    echo "快照不存在或不可读：$status"
fi

# 暂停标记位于音频 HAL 可读目录，影响下次加载，当前进程的映射单独检查。
[ ! -e /data/vendor/audio/codecinjector_spatializer.paused ] || echo '模块已暂停'
pid=$(pidof audiohalservice.qti)
if [ -z "$pid" ]; then
    echo 'audiohalservice.qti 未运行'
elif grep -qF libcodecinjector_spatializer.so "/proc/$pid/maps"; then
    echo 'Spatializer 已注入 audiohalservice.qti'
elif [ "$?" -eq 1 ]; then
    echo 'Spatializer 未加载'
else
    echo '无法读取音频 HAL 映射'
fi
route=$(dumpsys audio | grep -F 'can spatialize media 5.1:' | tail -n 1)
echo "${route:-can spatialize media 5.1: 未知}"
echo '在 SukiSU Ultra 模块页点击「打开」进入 WebUI 控制台。'
