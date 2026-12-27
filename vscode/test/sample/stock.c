#include <stdio.h>
#include "stock.h"

static int total;

int stock_add(int count) {
    total += count;
    stock_log("add");
    return total;
}

void stock_log(const char *text) {
    printf("%s if (text) {\n", text); /* while (1) { */
    total--;
}

void stats(void) { printf("a"); total = 0; }
