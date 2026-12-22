/* 【模块职责】描述一个已知上行的诊断定义与其兼容遍历序号。
 * 【上游入口与下游输出】各业务子域提供定义，ClientUplinkTable 供现有分派器查询。
 * 【线程模型与不变量】纯不可变数据；不含处理器或授权结果。
 * 【安全修改指南】保留诊断与真实路由界线，未实现动作不得伪报处理成功。
 */

package org.jfzr.protocol;

record UplinkDefinition(int catalogOrder, int opcode, int disposition, String name, String note) {}
