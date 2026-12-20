"""Owner-operated HVAC proof of concept. No listener, credential store or ignition commands."""
import argparse
import asyncio
import getpass
import sys


def state(snapshot):
    status = getattr(snapshot, 'status', None)
    return {1: 'on', 2: 'off'}.get(getattr(status, 'value', status), 'unknown')


async def run(client, vin, action, params=None, *, delay=asyncio.sleep):
    if action not in ('status', 'on', 'off'):
        raise ValueError('HVAC only')
    vehicles = await client.get_vehicles()
    if not vin or sum(car.vin == vin for car in vehicles) != 1:
        return 'vehicle_not_matched'
    before = state(await client.get_hvac_status(vin))
    if action == 'status':
        return before
    if before == action:
        return 'already_' + action
    if before == 'unknown':
        return 'unknown'
    if not client.commands_enabled:
        await client.verify_command_access(vin)
    if not client.commands_enabled:
        return 'not_authorized'
    if action == 'on':
        if params is None:
            return 'missing_settings'
        result = await client.start_climate(vin, params=params)
    else:
        result = await client.stop_climate(vin)
    if result.success is not True:
        return 'not_confirmed'
    # Never repeat a write, even when the cloud reports stale data.
    for wait in (4, 8, 12):
        await delay(wait)
        if state(await client.get_hvac_status(vin)) == action:
            return 'cloud_reports_' + action
    return 'not_confirmed'


async def main():
    from pybyd import BydClient, BydConfig
    from pybyd.models import ClimateStartParams, minutes_to_time_span

    parser = argparse.ArgumentParser()
    parser.add_argument('action', nargs='?', choices=['status','on','off'], default='status')
    args = parser.parse_args()
    if not sys.stdin.isatty():
        return 'interactive_terminal_required'
    vin = getpass.getpass('VIN: ').strip().upper()
    if len(vin) != 17 or not vin.isascii() or not vin.isalnum():
        return 'invalid_vin'
    user = getpass.getpass('BYD account: ')
    password = getpass.getpass('BYD password: ')
    pin = None
    if args.action != 'status':
        if input('Parked outdoors, unoccupied. Confirm HVAC ' + args.action + ' by typing YES: ') != 'YES':
            return 'cancelled'
        pin = getpass.getpass('BYD control PIN: ')
        if not pin:
            return 'cancelled'
    config = BydConfig(username=user, password=password, country_code='IL', language='he',
                       mqtt_enabled=False, control_pin=pin)
    params = ClimateStartParams(temperature=22.0, time_span=minutes_to_time_span(10)) if args.action == 'on' else None
    async with asyncio.timeout(90):
        async with BydClient(config) as client:
            return await run(client, vin, args.action, params)


if __name__ == '__main__':
    import logging
    logging.disable(logging.CRITICAL)
    try:
        print(asyncio.run(main()))
    except (KeyboardInterrupt, Exception):
        sys.exit('No confirmed result. Check the BYD app before retrying.')
