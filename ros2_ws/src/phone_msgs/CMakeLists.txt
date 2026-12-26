cmake_minimum_required(VERSION 3.8)
project(phone_msgs)

find_package(ament_cmake REQUIRED)
find_package(rosidl_default_generators REQUIRED)
find_package(std_msgs REQUIRED)

rosidl_generate_interfaces(${PROJECT_NAME}
  "msg/NaviInfo.msg"
  "msg/NaviState.msg"
  "msg/NaviAux.msg"
  "msg/RouteStep.msg"
  "msg/RouteMeta.msg"
  "msg/PhoneStatus.msg"
  "msg/GcjLocation.msg"
  "msg/InsState.msg"
  "msg/StatCount.msg"
  "msg/BridgeStats.msg"
  "msg/CameraMeta.msg"
  DEPENDENCIES std_msgs
)

ament_package()
