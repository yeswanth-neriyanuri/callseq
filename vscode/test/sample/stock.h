#define EACH(i, n) for (int i = 0; i < (n); i++)
#define TWICE(x) ((x) * 2)

int stock_add(int count);
void stock_log(const char *text);
void stats(void);
static inline int stock_inline(int n) { stock_log("inline"); return n; }
