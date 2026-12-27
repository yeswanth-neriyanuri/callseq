import asyncio
import threading

from store import Disk, Store, check


def branches(store: Store, names):
    if not names:
        check("none")
        return None
    if store.limit() > 3:
        first(names)
    elif len(names) > 2:
        second(first(names))
    else:
        check("few")
    for name in reversed(names):
        store.put(name)
    while True:
        try:
            store.get("a")
        except KeyError as e:
            check("key")
        finally:
            store.close()


def first(names):
    print(names)
    return names


def second(names):
    "Has a docstring"
    print("é", check("a")); check("b")
    return [first(n) for n in names if check(n)]


def threads(names):
    worker = threading.Thread(target=second, args=(names,))
    worker.start()
    names.sort(key=first)
    names.sort(key=lambda n: check(n))

    def inner():
        print("inner")
        check("inner")

    inner()


async def tasks():
    await asyncio.gather(fetch("a"), fetch("b"))
    await fetch("c")


async def fetch(name):
    print(name)
    check(name)


def create():
    disk = Disk(3)
    disk.close()
    create()


def unknown(thing):
    thing.vanish()
    match thing:
        case 1 | 2:
            check("one")
        case _:
            check("other")
