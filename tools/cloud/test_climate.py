import unittest
from types import SimpleNamespace as Box
from unittest.mock import AsyncMock
from climate import run


class ClimateTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.c = c = AsyncMock()
        c.commands_enabled = True
        c.get_vehicles.return_value = [Box(vin='mine')]
        c.start_climate.return_value = c.stop_climate.return_value = Box(success=True)

    async def check(self, action, *values):
        self.c.get_hvac_status.side_effect = [Box(status=v) for v in values]
        return await run(self.c, 'mine', action, object(), delay=AsyncMock())

    async def test_on(self):
        self.assertEqual(await self.check('on', 2, 2, 1), 'cloud_reports_on')
        self.c.start_climate.assert_awaited_once()

    async def test_off(self):
        self.assertEqual(await self.check('off', 1, 2), 'cloud_reports_off')
        self.c.stop_climate.assert_awaited_once()

    async def test_stale(self):
        self.assertEqual(await self.check('on', 2, 2, 2, 2), 'not_confirmed')
        self.c.start_climate.assert_awaited_once()

    async def test_no_write(self):
        self.assertEqual(await self.check('status', 1), 'on')
        self.assertEqual(await self.check('on', 1), 'already_on')
        self.assertEqual(await self.check('on', None), 'unknown')
        self.c.commands_enabled = False
        self.assertEqual(await self.check('on', 2), 'not_authorized')
        self.c.get_vehicles.return_value = [Box(vin='other')]
        self.assertEqual(await self.check('on'), 'vehicle_not_matched')
        self.c.start_climate.assert_not_awaited()
        self.c.stop_climate.assert_not_awaited()
