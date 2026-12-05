# -*- coding: utf-8 -*-
"""演示数据生成器需求侧单元测试。

覆盖销售出库连续化改造引入的纯函数：需求档位、客户偏好、日需求曲线。
运行：在 generator 目录执行 python -m unittest -v
"""
from __future__ import annotations

import sys
import unittest
from datetime import date
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parent))

import generate_demo_data as g


def make_product(product_id: int, parent_name: str = "乳制品", monthly: int = 300):
    """构造仅含档位分配所需字段的轻量商品对象。"""
    return SimpleNamespace(
        id=product_id,
        parent_name=parent_name,
        monthly_demand=monthly,
        seasonal={month: 1.0 for month in range(1, 13)},
    )


class PackUnitTest(unittest.TestCase):
    def test_pack_variant_switches_to_group_and_scales_values(self):
        unit, pack_size, price, sale, safety, monthly = g.apply_pack_unit(
            "瓶", "500ml/瓶×3装", 459, 656, 44, 300)
        self.assertEqual(unit, "组")
        self.assertEqual(pack_size, 3)
        self.assertEqual(price, 1377)
        self.assertEqual(sale, 1968)
        self.assertEqual(safety, 15)
        self.assertEqual(monthly, 100)

    def test_two_pack_and_base_spec(self):
        unit, pack_size, price, sale, safety, monthly = g.apply_pack_unit(
            "盒", "750g/盒×2装", 100, 150, 10, 51)
        self.assertEqual((unit, pack_size), ("组", 2))
        self.assertEqual((price, sale), (200, 300))
        self.assertEqual((safety, monthly), (5, 26))
        base = g.apply_pack_unit("瓶", "500ml/瓶", 459, 656, 44, 300)
        self.assertEqual(base, ("瓶", 1, 459, 656, 44, 300))


class DemandTierTest(unittest.TestCase):
    def setUp(self):
        self.products = [make_product(index) for index in range(2000)]
        g.assign_demand_tiers(self.products)

    def test_every_product_has_tier(self):
        for product in self.products:
            self.assertIn(product.demand_tier, {"A", "B", "C"})

    def test_tier_ratio(self):
        counts = {"A": 0, "B": 0, "C": 0}
        for product in self.products:
            counts[product.demand_tier] += 1
        total = len(self.products)
        self.assertAlmostEqual(counts["A"] / total, 0.30, delta=0.04)
        self.assertAlmostEqual(counts["B"] / total, 0.50, delta=0.05)

    def test_slow_mover_ratio(self):
        slow = sum(1 for product in self.products if product.slow_mover)
        total = len(self.products)
        self.assertGreaterEqual(slow / total, 0.10)
        self.assertLessEqual(slow / total, 0.15)

    def test_zero_sales_subset_of_slow(self):
        for product in self.products:
            if product.zero_sales:
                self.assertTrue(product.slow_mover, "零销商品必须同时是慢销商品")

    def test_zero_sales_ratio(self):
        zero = sum(1 for product in self.products if product.zero_sales)
        self.assertGreaterEqual(zero / len(self.products), 0.05)
        self.assertLessEqual(zero / len(self.products), 0.08)

    def test_reproducible_with_own_seed(self):
        others = [make_product(index) for index in range(2000)]
        g.assign_demand_tiers(others)
        self.assertEqual(
            [p.demand_tier for p in self.products],
            [p.demand_tier for p in others],
        )


class CustomerPreferenceTest(unittest.TestCase):
    def setUp(self):
        self.customers = [
            SimpleNamespace(id=index, warehouse_index=index % 5)
            for index in range(200)
        ]
        g.assign_customer_preferences(self.customers)

    def test_preference_count(self):
        for customer in self.customers:
            self.assertGreaterEqual(len(customer.preferred_parents), 1)
            self.assertLessEqual(len(customer.preferred_parents), 3)

    def test_preference_is_valid_category(self):
        for customer in self.customers:
            for parent in customer.preferred_parents:
                self.assertIn(parent, g.CATEGORY_PROFILE)

    def test_preference_reproducible(self):
        others = [
            SimpleNamespace(id=index, warehouse_index=index % 5)
            for index in range(200)
        ]
        g.assign_customer_preferences(others)
        self.assertEqual(
            [c.preferred_parents for c in self.customers],
            [c.preferred_parents for c in others],
        )


class DailyDemandTest(unittest.TestCase):
    def test_positive(self):
        product = make_product(1, monthly=300)
        self.assertGreater(g.daily_demand(product, date(2026, 12, 1)), 0)

    def test_weekly_pattern_weekend_heavy(self):
        """乳制品属于周末偏高的快消品。"""
        product = make_product(1, parent_name="乳制品", monthly=300)
        weekday = g.daily_demand(product, date(2026, 12, 1))   # 周二
        weekend = g.daily_demand(product, date(2026, 12, 5))   # 周六
        self.assertGreater(weekend, weekday)

    def test_weekly_pattern_weekday_heavy(self):
        """日用五金属于工作日偏高的品类。"""
        product = make_product(1, parent_name="日用五金", monthly=120)
        weekday = g.daily_demand(product, date(2026, 12, 1))   # 周二
        weekend = g.daily_demand(product, date(2026, 12, 5))   # 周六
        self.assertGreater(weekday, weekend)

    def test_monthly_average_close_to_profile(self):
        """全年日均乘 365 应接近月需求乘季节平均后的年量。"""
        product = make_product(1, parent_name="乳制品", monthly=300)
        total = sum(
            g.daily_demand(product, date(2025, 12, 1) + __import__("datetime").timedelta(days=offset))
            for offset in range(365)
        )
        self.assertAlmostEqual(total / (300 * 12), 1.0, delta=0.20)


if __name__ == "__main__":
    unittest.main(verbosity=2)