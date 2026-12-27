import abc


def check(name):
    print(name)
    return len(name) > 1


class Store(abc.ABC):
    """What the shop keeps its things in."""

    def __init__(self, size):
        check("size")
        self.size = size

    @abc.abstractmethod
    def put(self, name): ...

    def get(self, name):
        raise NotImplementedError("get")

    def close(self):
        print("close")
        check("close")

    def limit(self):
        return self.size


class Disk(Store):
    def put(self, name):
        print("disk")
        check(name)

    def get(self, name):
        print("disk")
        return check(name)


class Memory(Store):
    def put(self, name):
        print("memory")
        return check(name) or check("é" + name)

    def close(self):
        super().close()
        check("memory")
