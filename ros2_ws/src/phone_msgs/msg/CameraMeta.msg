# 前视相机帧元数据，与 /phone/camera/front/image/compressed 同帧发布，header.stamp 相同。
# t_exp_ns 为手机端曝光时刻（CLOCK_BOOTTIME，elapsedRealtimeNanos）。
# clock_offset_ns 为 电脑时钟 - 手机单调时钟 的偏移估计，曝光时刻换算到电脑时钟的方法是
# t_pc = t_exp_ns + clock_offset_ns；0 表示尚未得到估计。
std_msgs/Header header
uint32 frame_id
int64 t_exp_ns
int64 exposure_ns
int32 iso
uint16 width
uint16 height
uint8 format
int64 clock_offset_ns
