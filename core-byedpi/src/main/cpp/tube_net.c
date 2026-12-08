/*
 * Сколько раз повторять SYN при соединении byedpi с сайтом.
 *
 * byedpi ставит каждому исходящему сокету TCP_SYNCNT = 1: один повтор, и через ~3 с соединение считается
 * неудачным (клиент получает «SOCKS: Host unreachable»). В сетях, где SYN иногда теряются (офисный Wi-Fi,
 * перегруженная точка доступа), так рвалась заметная доля соединений с YouTube — подбор считал
 * рабочие стратегии сломанными, а лента и видео не грузились. Исходники byedpi не меняем: setsockopt
 * подменяется при линковке (-Wl,--wrap=setsockopt) и поднимает только это значение до TUBE_SYN_RETRIES
 * (SYN в 0, 1, 3 с — отказ примерно через 7 с: укладывается в срок проверки стратегии). Остальные опции — как есть.
 */
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/socket.h>

#define TUBE_SYN_RETRIES 2

int __real_setsockopt(int fd, int level, int name, const void *value, socklen_t len);

int __wrap_setsockopt(int fd, int level, int name, const void *value, socklen_t len)
{
    if (level == IPPROTO_TCP && name == TCP_SYNCNT && value && len == sizeof(int)
            && *(const int *)value < TUBE_SYN_RETRIES) {
        int retries = TUBE_SYN_RETRIES;
        return __real_setsockopt(fd, level, name, &retries, sizeof(retries));
    }
    return __real_setsockopt(fd, level, name, value, len);
}
