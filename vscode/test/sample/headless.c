#include <not_installed.h>
#include "config_that_was_not_generated.h"
#include "stock.h"

static void helper(void) { stock_log("helper"); }

int main(int argc, char **argv) {
    struct missing_options options[] = { {"a", MISSING_ARGUMENT, 0, 'a'}, {0, 0, 0, 0} };
    missing_type_t base = missing_init(MISSING_FLAG);
    helper();
#ifdef NEVER
    helper();
#endif
    missing_call(base, options);
#ifdef NEVER
    stock_log("one");
#else
    stock_log("other");
#endif
    stock_add(argc);
    return 0;
}
