import asyncio

from ytmp_ytm.watchdog import Watchdog


class Clock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now


def test_stops_when_the_loop_or_the_threads_are_stuck():
    clock = Clock()
    stopped = []
    dog = Watchdog(stuck_s=600, check_s=60, stop=lambda: stopped.append(True), clock=clock)
    clock.now += 300
    assert not dog.check()
    clock.now += 400
    assert dog.check()
    assert stopped == [True]


def test_beats_keep_it_alive():
    clock = Clock()
    stopped = []
    dog = Watchdog(stuck_s=600, check_s=0.01, stop=lambda: stopped.append(True), clock=clock)

    async def run():
        task = asyncio.get_running_loop().create_task(dog.beat())
        clock.now += 700
        await asyncio.sleep(0.1)
        task.cancel()

    asyncio.run(run())
    assert not dog.check()
    assert stopped == []
