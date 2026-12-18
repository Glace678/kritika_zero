// 【模块职责】围绕生产旋转残差求解器输出小角极限和解析导数。
// 【上游入口与下游输出】可信采集器从标准输入提交测试旋量；标准输出给高精度参考读取。
// 【线程模型与不变量】只在独立进程顺序解析，不推进房间或混入人为期望值。
// 【安全修改指南】改列序时同步复算器和拒绝测试，不用有限差分取代生产导数。

#include <iomanip>
#include <iostream>
#include "rotation.hpp"

using zenith::physics::EulerPoincare;

int main()
{
    double x, y, z;
    std::cout << std::setprecision(17);
    while (std::cin >> x >> y >> z)
    {
        const auto contact = EulerPoincare::at({1.25, 1.75, 2.25}, {x, y, z});
        const auto result = contact.value();
        std::cout << contact.factors.sinc << ' ' << contact.factors.cosc;
        std::cout << ' ' << result.x << ' ' << result.y << ' ' << result.z;
        for (auto direction : {zenith::physics::Vector{1, 0, 0},
                               zenith::physics::Vector{0, 1, 0},
                               zenith::physics::Vector{0, 0, 1}})
        {
            const auto d = contact.derivative(direction);
            std::cout << ' ' << d.x << ' ' << d.y << ' ' << d.z;
        }
        std::cout << '\n';
    }
}
