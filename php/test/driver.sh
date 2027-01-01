#!/bin/sh
# The driver, with the arguments of calls in each trace, as PHP has them unless somebody turns them off.
exec php -d zend.exception_ignore_args=0 -d display_errors=stderr "$(dirname "$0")/driver.php"
