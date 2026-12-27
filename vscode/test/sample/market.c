#include <pthread.h>
#include <stdlib.h>
#include "stock.h"

static int check(int n) { stock_log("check"); return n; }
static int size(void) { return 3; }

static void *work(void *arg) {
    check(1);
    return arg;
}

int branches(int n)
{
    if (n < 0) {
        check(n);
        return -1;
    } else if (n == 0)
        stock_add(0);
    else
        stock_add(check(size()));
    if (check(n) > 3)
        goto fail;
    if (n == 5)
        check(5);
    else if (check(n) == 6)
        check(6);
    else
        check(7);
    switch (n) {
    case 1:
    case 2:
        stock_add(1);
        break;
    default: {
        check(2);
    }
    }
    for (int i = check(0); i < check(9); i = stock_add(i))
        check(i);
    do {
        check(3);
    } while (n-- > 0);
    EACH(i, 3) {
        check(TWICE(i));
    }
#ifdef NEVER
    check(4);
#else
    check(5);
#endif
#if 0
    check(6);
#endif
    return n > 1 ? check(7) : stock_inline(8);
fail:
    stock_log("fail");
    return 0;
}

void threads(void) {
    pthread_t thread;
    int (*handler)(int) = check;
    pthread_create(&thread, NULL, work, NULL);
    handler(1);
    stats();
    threads();
}
